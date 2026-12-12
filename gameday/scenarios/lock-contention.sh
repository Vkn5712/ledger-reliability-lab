# shellcheck shell=bash
# shellcheck disable=SC2034,SC2154  # sourced by gameday/run.sh, which reads TITLE, EXPECTED_ALERTS and MUST_NOT_PAGE and sets out, window and t_mitigate
# A "migration" takes an exclusive lock on the accounts table and keeps its transaction open.
# Every balance read and transfer queues behind it until statement_timeout (3 s) cancels it.
TITLE="Lock held by a long-running migration"
EXPECTED_ALERTS=(LedgerErrorBudgetBurnFast LedgerLatencyBudgetBurnFast PostgresLongRunningTransaction)

prepare() { :; }

inject() {
  docker compose exec -d -T -e PGAPPNAME=gameday-migration postgres \
    psql -U ledger -d ledger -X -c "BEGIN; LOCK TABLE accounts IN ACCESS EXCLUSIVE MODE; SELECT pg_sleep(3600); COMMIT;"
}

# Runbook postgres-long-running-transaction.md: find who blocks the waiting queries, save what
# it was doing, terminate it.
mitigate() {
  psql_exec -c "
    SELECT blocker.pid, blocker.application_name, blocker.state,
           date_trunc('second', now() - blocker.xact_start) AS transaction_age,
           count(waiter.pid) AS queries_waiting,
           left(blocker.query, 80) AS query
    FROM pg_stat_activity waiter
    JOIN pg_stat_activity blocker ON blocker.pid = ANY (pg_blocking_pids(waiter.pid))
    GROUP BY 1, 2, 3, 4, 6;" > "$out/blockers.txt"
  cat "$out/blockers.txt" >&2
  psql_exec -At -c "
    SELECT pg_terminate_backend(pid), pid, application_name FROM pg_stat_activity
    WHERE pid IN (SELECT unnest(pg_blocking_pids(pid)) FROM pg_stat_activity WHERE wait_event_type = 'Lock');" >&2
}

evidence() {
  local pool_saturated
  pool_saturated=$(prom_value "max_over_time(ledger_db_pool_connections{state=\"pending\"}[$window])")
  jq --arg p "$pool_saturated" '.max_requests_waiting_for_pool = ($p | tonumber? // null)' \
    "$out/result.json" > "$out/tmp" && mv "$out/tmp" "$out/result.json"
}
