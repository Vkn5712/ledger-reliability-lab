# shellcheck shell=bash
# shellcheck disable=SC2034,SC2154  # sourced by gameday/run.sh, which reads TITLE, EXPECTED_ALERTS and MUST_NOT_PAGE and sets out, window and t_mitigate
# PostgreSQL crashes (SIGKILL, no clean shutdown) and stays down until someone starts it.
TITLE="PostgreSQL crash"
EXPECTED_ALERTS=(PostgresDown LedgerErrorBudgetBurnFast)

prepare() { :; }

inject() {
  docker compose kill -s SIGKILL postgres >&2
}

# Runbook postgres-down.md: confirm it is down, start it, watch crash recovery finish.
mitigate() {
  docker compose start postgres >&2
  local i
  for i in $(seq 1 60); do
    docker compose exec -T postgres pg_isready -U ledger -d ledger >/dev/null 2>&1 && break
    sleep 2
  done
}

# One cause, one page: LedgerNotReady fires in Prometheus too, but Alertmanager should have
# inhibited it while PostgresDown was firing, so the pager never heard about it.
evidence() {
  local paged
  paged=$(jq '[.[] | select(.receiver == "page") | .alerts[] | select(.alertname == "LedgerNotReady")] | length' \
    "$out/notifications.json")
  grep -E "database system was interrupted|automatic recovery|redo done|ready to accept" "$out/postgres.log" \
    > "$out/crash-recovery.txt" || true
  jq --argjson paged "$paged" '.ledger_not_ready_pages = $paged' "$out/result.json" > "$out/tmp" && mv "$out/tmp" "$out/result.json"
}
