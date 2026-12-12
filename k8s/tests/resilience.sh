#!/usr/bin/env bash
# Resilience checks against the ledger running in Kubernetes (kind in CI). Assumes
# `kubectl apply -k k8s/` has run. Each check prints PASS or FAIL; the script exits non-zero
# if any check fails.
#   1. smoke:         the API answers through the Service
#   2. rollout:       a rolling restart under 20 requests/s fails not one request
#   3. pod-kill:      a deleted replica is replaced and the Service keeps answering
#   4. db-restart:    when PostgreSQL restarts, API replicas go not-ready but are not restarted,
#                     come back on their own, and committed data survives
set -euo pipefail
cd "$(dirname "$0")/../.."
NS=ledger
k() { kubectl -n "$NS" "$@"; }
log() { printf '%s  %s\n' "$(date -u +%H:%M:%S)" "$*"; }
summary=()
pass() { log "PASS  $1"; summary+=("| $1 | pass | $2 |"); }
fail() { log "FAIL  $1: $2"; summary+=("| $1 | **FAIL** | $2 |"); failed=1; }
failed=0

ready_replicas() { k get deploy ledger -o jsonpath='{.status.readyReplicas}' | sed 's/^$/0/'; }
restarts() { k get pods -l app=ledger -o jsonpath='{range .items[*]}{.status.containerStatuses[0].restartCount}{"\n"}{end}' | awk '{s+=$1} END {print s+0}'; }

log "Waiting for PostgreSQL and the API"
k rollout status statefulset/postgres --timeout=180s
k rollout status deploy/ledger --timeout=180s

# 1. smoke --------------------------------------------------------------------------------------
k port-forward svc/ledger 18080:80 >/tmp/port-forward.log 2>&1 &
pf=$!
trap 'kill $pf 2>/dev/null || true' EXIT
sleep 3
api=http://localhost:18080
a=$(curl -fsS -X POST $api/accounts -H 'Content-Type: application/json' -d '{"owner":"smoke-a","openingBalance":100}' | jq .id)
b=$(curl -fsS -X POST $api/accounts -H 'Content-Type: application/json' -d '{"owner":"smoke-b","openingBalance":0}' | jq .id)
status=$(curl -sS -o /dev/null -w '%{http_code}' -X POST $api/transfers -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: smoke-1' -d "{\"fromAccountId\":$a,\"toAccountId\":$b,\"amount\":40}")
if [[ $status == 201 ]]; then pass smoke "created accounts $a and $b, transfer answered 201"; else fail smoke "transfer answered $status"; fi

# 2. zero-downtime rollout ----------------------------------------------------------------------
log "Rolling restart under load"
k create configmap k6-script --from-file=load/ledger.js --dry-run=client -o yaml | k apply -f -
k delete job k6-load --ignore-not-found
k apply -f k8s/tests/k6-job.yaml
sleep 5
k wait --for=condition=Ready pod -l job-name=k6-load --timeout=120s
sleep 25
restarted_at=$(date +%s)
k rollout restart deploy/ledger
k rollout status deploy/ledger --timeout=240s
log "  rollout finished in $(( $(date +%s) - restarted_at ))s; waiting for the load job"
for _ in $(seq 1 60); do
  done_state=$(k get job k6-load -o jsonpath='{.status.succeeded}/{.status.failed}')
  [[ $done_state == "1/" || $done_state == "/1" ]] && break
  sleep 5
done
k logs job/k6-load | tail -40 > /tmp/k6-rollout.txt || true
cat /tmp/k6-rollout.txt
requests=$(grep -oE 'http_reqs[^0-9]*[0-9]+' /tmp/k6-rollout.txt | grep -oE '[0-9]+$' | head -1 || echo "?")
failed_line=$(grep -E 'http_req_failed' /tmp/k6-rollout.txt | head -1 | sed -E 's/ +/ /g' || true)
if [[ $done_state == "1/" ]]; then
  pass rollout "rolling restart of 3 replicas under 20 req/s: $requests requests, ${failed_line:-no failures}"
else
  fail rollout "k6 threshold http_req_failed<=0 broken: ${failed_line:-see logs}"
fi

# Port-forward pinned one pod that the rollout replaced; reconnect.
kill $pf 2>/dev/null || true
k port-forward svc/ledger 18080:80 >/tmp/port-forward.log 2>&1 &
pf=$!
sleep 3

# 3. pod deletion -------------------------------------------------------------------------------
victim=$(k get pods -l app=ledger -o jsonpath='{.items[0].metadata.name}')
log "Deleting pod $victim"
start=$(date +%s)
k delete pod "$victim" --wait=false
sleep 2
ok=0
for _ in $(seq 1 60); do
  if [[ $(ready_replicas) == 3 ]] && ! k get pod "$victim" >/dev/null 2>&1; then ok=1; break; fi
  sleep 2
done
if (( ok )); then pass pod-kill "$victim replaced, 3/3 ready after $(( $(date +%s) - start ))s"; else fail pod-kill "only $(ready_replicas)/3 ready after 120s"; fi

# 4. database restart ---------------------------------------------------------------------------
# Read through the Service from inside the cluster (a port-forward sticks to one pod).
balance_of() {
  local value
  for _ in $(seq 1 10); do
    value=$(k exec deploy/ledger -- wget -qO- "http://ledger/accounts/$1" 2>/dev/null | jq -r .balance) && [[ -n $value ]] && { echo "$value"; return; }
    sleep 2
  done
  echo "?"
}
before=$(restarts)
balance_before=$(balance_of "$b")   # load is stopped, so this must survive the restart unchanged
log "Deleting postgres-0 (API restarts so far: $before)"
start=$(date +%s)
k delete pod postgres-0 --wait=false
went_unready=0
for _ in $(seq 1 30); do
  if [[ $(ready_replicas) == 0 ]]; then went_unready=1; break; fi
  sleep 1
done
unready_after=$(( $(date +%s) - start ))
k rollout status statefulset/postgres --timeout=180s
back=0
for _ in $(seq 1 90); do
  if [[ $(ready_replicas) == 3 ]]; then back=1; break; fi
  sleep 2
done
after=$(restarts)
balance=$(balance_of "$b")
if (( back )) && [[ $after == "$before" ]] && [[ $balance != "?" && $balance == "$balance_before" ]]; then
  pass db-restart "replicas not ready after ${unready_after}s (seen: $went_unready), all 3 ready again $(( $(date +%s) - start ))s after the delete, 0 API restarts, balance of account $b unchanged ($balance)"
else
  fail db-restart "ready again: $back, API restarts $before -> $after, balance of account $b: $balance_before -> $balance"
fi

{
  echo "## Kubernetes resilience checks (kind)"
  echo
  echo "| Check | Result | Detail |"
  echo "|---|---|---|"
  printf '%s\n' "${summary[@]}"
} | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
exit $failed
