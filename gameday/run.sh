#!/usr/bin/env bash
# Game day: break one thing on purpose under steady load, and check that monitoring notices,
# the runbook fix works, and the alerts clear.
#
#   gameday/run.sh db-outage | lock-contention | missing-index
#
# Steps: fresh stack -> steady load -> quiet baseline (no alert may fire) -> inject the failure
# -> wait for the expected alerts -> apply the fix from the runbook -> wait for the API to
# recover and the alerts to clear -> write results/<scenario>.json and .md.
# Exits non-zero if an expected alert never fired or never cleared, or if anything fired
# during the baseline.
set -euo pipefail
cd "$(dirname "$0")/.."
# shellcheck source=gameday/lib.sh
source gameday/lib.sh

scenario=${1:?usage: gameday/run.sh <scenario>}
[[ -f gameday/scenarios/$scenario.sh ]] || { echo "unknown scenario: $scenario" >&2; exit 2; }
# Each scenario defines TITLE, EXPECTED_ALERTS, prepare, inject and mitigate.
# shellcheck source=/dev/null
source "gameday/scenarios/$scenario.sh"

BASELINE_SECONDS=${BASELINE_SECONDS:-120}
DETECT_TIMEOUT=${DETECT_TIMEOUT:-480}
RESOLVE_TIMEOUT=${RESOLVE_TIMEOUT:-900}
out=results/$scenario
mkdir -p "$out"
failures=()

log "== Game day: $TITLE"
log "Starting a fresh stack"
docker compose --profile load down -v --remove-orphans >/dev/null 2>&1 || true
if [[ ${SKIP_BUILD:-0} == 1 ]]; then
  docker compose up -d --wait >&2      # CI loads a prebuilt ledger:local image
else
  docker compose up -d --build --wait >&2
fi

prepare

log "Starting steady load (k6, ${LOAD_RATE:-20} requests/s)"
LOAD_DURATION=60m docker compose --profile load up -d k6 >&2
log "Quiet baseline for ${BASELINE_SECONDS}s"
sleep "$BASELINE_SECONDS"
baseline_alerts=$(firing_alerts)
if [[ -n $baseline_alerts ]]; then
  failures+=("alerts fired during the healthy baseline: $baseline_alerts")
fi

log "Injecting: $TITLE"
t_inject=$(now)
inject

declare -A detected_after
for alert in "${EXPECTED_ALERTS[@]}"; do
  if wait_for_alert "$alert" firing $(( DETECT_TIMEOUT - ($(now) - t_inject) )); then
    detected_after[$alert]=$(( $(now) - t_inject ))
    log "  $alert firing ${detected_after[$alert]}s after injection"
  else
    detected_after[$alert]=null
    failures+=("$alert never fired")
  fi
done
firing_at_peak=$(firing_alerts)

log "Mitigating (runbook step)"
t_mitigate=$(now)
mitigate
if wait_until_healthy 300; then
  recovered_after=$(( $(now) - t_mitigate ))
  log "  API healthy ${recovered_after}s after the fix"
else
  recovered_after=null
  failures+=("API did not recover within 300s of the fix")
fi

declare -A resolved_after
for alert in "${EXPECTED_ALERTS[@]}"; do
  if wait_for_alert "$alert" inactive $(( RESOLVE_TIMEOUT - ($(now) - t_mitigate) )); then
    resolved_after[$alert]=$(( $(now) - t_mitigate ))
    log "  $alert cleared ${resolved_after[$alert]}s after the fix"
  else
    resolved_after[$alert]=null
    failures+=("$alert did not clear")
  fi
done
t_end=$(now)

log "Collecting results"
docker compose --profile load stop k6 >/dev/null 2>&1 || true
window="$(( t_end - t_inject ))s"
requests=$(prom_value "sum(increase(http_server_request_duration_seconds_count{job=\"ledger\"}[$window]))")
failed=$(prom_value "sum(increase(http_server_request_duration_seconds_count{job=\"ledger\",status=~\"5..\"}[$window])) or vector(0)")
slow=$(prom_value "sum(increase(http_server_request_duration_seconds_count{job=\"ledger\"}[$window])) - sum(increase(http_server_request_duration_seconds_bucket{job=\"ledger\",le=\"0.5\"}[$window]))")
curl -fsS "$SINK_URL/notifications" > "$out/notifications.json"
if [[ ${MUST_NOT_PAGE:-0} == 1 ]]; then
  pages=$(jq '[.[] | select(.receiver == "page" and .status == "firing")] | length' "$out/notifications.json")
  (( pages == 0 )) || failures+=("paged $pages time(s); this incident should only raise a ticket")
fi
docker compose logs --no-color --timestamps ledger > "$out/ledger.log" 2>&1 || true
docker compose logs --no-color --timestamps postgres > "$out/postgres.log" 2>&1 || true
docker compose --profile load logs --no-color k6 > "$out/k6.log" 2>&1 || true

detections=$(for a in "${EXPECTED_ALERTS[@]}"; do printf '%s\t%s\t%s\n' "$a" "${detected_after[$a]}" "${resolved_after[$a]}"; done \
  | jq -R -s 'split("\n") | map(select(length > 0) | split("\t") | {alert: .[0], fired_after_s: (.[1] | tonumber? // null), cleared_after_fix_s: (.[2] | tonumber? // null)})')
failures_json=$(printf '%s\n' "${failures[@]+"${failures[@]}"}" | jq -R -s 'split("\n") | map(select(length > 0))')

jq -n \
  --arg scenario "$scenario" --arg title "$TITLE" \
  --arg injected_at "$(date -u -d "@$t_inject" +%Y-%m-%dT%H:%M:%SZ)" \
  --argjson baseline_s "$BASELINE_SECONDS" \
  --argjson mitigated_after_s $(( t_mitigate - t_inject )) \
  --argjson recovered_after_fix_s "$recovered_after" \
  --argjson incident_s $(( t_end - t_inject )) \
  --arg firing_at_peak "$firing_at_peak" \
  --argjson alerts "$detections" \
  --arg requests "$requests" --arg failed "$failed" --arg slow "$slow" \
  --slurpfile notifications "$out/notifications.json" \
  --argjson failures "$failures_json" \
  '{scenario: $scenario, title: $title, injected_at: $injected_at, baseline_s: $baseline_s,
    alerts: $alerts, firing_at_peak: ($firing_at_peak | split(",") | map(select(length > 0))),
    mitigated_after_s: $mitigated_after_s, recovered_after_fix_s: $recovered_after_fix_s,
    window_s: $incident_s,
    requests: {total: ($requests | tonumber | round), failed_5xx: ($failed | tonumber | round),
               slower_than_500ms: ($slow | tonumber | round)},
    notifications: [$notifications[0][] | select(.receiver != "watchdog")
                    | {received_at, receiver, status, alerts: [.alerts[].alertname] | unique}],
    watchdog_heartbeats: [$notifications[0][] | select(.receiver == "watchdog")] | length,
    failures: $failures, passed: ($failures | length == 0)}' > "$out/result.json"

if declare -F evidence >/dev/null; then
  evidence
fi

gameday/report.sh "$out/result.json" > "$out/summary.md"
cat "$out/summary.md" >&2
if [[ -n ${GITHUB_STEP_SUMMARY:-} ]]; then
  cat "$out/summary.md" >> "$GITHUB_STEP_SUMMARY"
fi

if (( ${#failures[@]} > 0 )); then
  log "FAILED: ${failures[*]}"
  exit 1
fi
log "Game day passed"
