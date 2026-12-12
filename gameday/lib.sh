#!/usr/bin/env bash
# Helpers shared by the game-day scenarios. Needs: docker compose, curl, jq.

PROM_URL=${PROM_URL:-http://localhost:9090}
API_URL=${API_URL:-http://localhost:8080}
SINK_URL=${SINK_URL:-http://localhost:9095}

log() { printf '%s  %s\n' "$(date -u +%H:%M:%S)" "$*" >&2; }

now() { date +%s; }

# psql inside the postgres container. Extra arguments go to psql (-c "...", -f -, etc.).
psql_exec() {
  docker compose exec -T postgres psql -U ledger -d ledger -v ON_ERROR_STOP=1 -X "$@"
}

# One number from an instant PromQL query; "NaN" when there is no result.
prom_value() {
  curl -fsS --get "$PROM_URL/api/v1/query" --data-urlencode "query=$1" \
    | jq -r '.data.result[0].value[1] // "NaN"'
}

# firing, pending or inactive, as Prometheus sees it right now.
alert_state() {
  curl -fsS "$PROM_URL/api/v1/alerts" | jq -r --arg name "$1" '
    [.data.alerts[] | select(.labels.alertname == $name) | .state]
    | if index("firing") then "firing" elif index("pending") then "pending" else "inactive" end'
}

# Names of alerts firing now, except the always-on Watchdog.
firing_alerts() {
  curl -fsS "$PROM_URL/api/v1/alerts" \
    | jq -r '[.data.alerts[] | select(.state == "firing" and .labels.alertname != "Watchdog") | .labels.alertname] | unique | join(",")'
}

# wait_for_alert NAME STATE TIMEOUT_SECONDS: polls every 5 s; returns 1 on timeout.
wait_for_alert() {
  local name=$1 want=$2 timeout=$3 start state
  start=$(now)
  while true; do
    state=$(alert_state "$name" || echo unknown)
    if [[ $state == "$want" ]]; then
      return 0
    fi
    if (( $(now) - start >= timeout )); then
      log "  $name still $state after ${timeout}s (wanted $want)"
      return 1
    fi
    sleep 5
  done
}

# True when the API answers a read and a write correctly, five times in a row.
api_healthy() {
  local i
  for i in 1 2 3 4 5; do
    curl -fsS -o /dev/null --max-time 2 "$API_URL/accounts/1" || return 1
    curl -fsS -o /dev/null --max-time 2 -X POST "$API_URL/transfers" \
      -H 'Content-Type: application/json' -H "Idempotency-Key: gameday-probe-$(now)-$i-$RANDOM" \
      -d '{"fromAccountId":1,"toAccountId":2,"amount":0.01,"reference":"gameday probe"}' || return 1
  done
}

# wait_until_healthy TIMEOUT_SECONDS
wait_until_healthy() {
  local timeout=$1 start
  start=$(now)
  until api_healthy; do
    if (( $(now) - start >= timeout )); then
      return 1
    fi
    sleep 2
  done
}
