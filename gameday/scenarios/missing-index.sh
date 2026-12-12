# shellcheck shell=bash
# shellcheck disable=SC2034,SC2154  # sourced by gameday/run.sh, which reads TITLE, EXPECTED_ALERTS and MUST_NOT_PAGE and sets out, window and t_mitigate
# A bad migration drops the index behind the statement endpoint. Every statement call now reads
# the whole ledger_entries table (millions of rows) instead of 20 index entries.
#
# The first run of this game day expected a latency page and got none: with 3 million rows the
# query went from about 2 ms to 67 ms, 30 times slower but far inside the 500 ms SLO. Users did
# not feel it, so not paging was right. What should happen is a ticket from the database side,
# and no page. That is what this scenario now checks.
TITLE="Index dropped by a bad migration"
EXPECTED_ALERTS=(PostgresHighSequentialScans)
MUST_NOT_PAGE=1
HISTORY_TRANSFERS=${HISTORY_TRANSFERS:-1500000}

STATEMENT_QUERY="SELECT transfer_id, amount, created_at FROM ledger_entries WHERE account_id = 7
                 ORDER BY created_at DESC, id DESC LIMIT 20"

prepare() {
  log "Seeding $HISTORY_TRANSFERS historical transfers ($(( HISTORY_TRANSFERS * 2 )) ledger entries)"
  local started
  started=$(now)
  psql_exec -q -v transfers="$HISTORY_TRANSFERS" -f - < gameday/sql/seed-history.sql >&2
  log "  seeded in $(( $(now) - started ))s"
  psql_exec -c "EXPLAIN (ANALYZE, BUFFERS) $STATEMENT_QUERY" > "$out/plan-1-with-index.txt"
}

inject() {
  psql_exec -c "DROP INDEX idx_ledger_entries_account_created" >&2
  psql_exec -c "EXPLAIN (ANALYZE, BUFFERS) $STATEMENT_QUERY" > "$out/plan-2-without-index.txt"
}

# Runbook postgres-high-sequential-scans.md: find the slow query in pg_stat_statements, read its
# plan, recreate the index without blocking writes.
mitigate() {
  psql_exec -c "
    SELECT calls, round(mean_exec_time::numeric, 1) AS mean_ms, round(total_exec_time::numeric) AS total_ms,
           left(regexp_replace(query, '\s+', ' ', 'g'), 100) AS query
    FROM pg_stat_statements WHERE query ILIKE '%ledger_entries%'
    ORDER BY total_exec_time DESC LIMIT 5;" > "$out/top-queries.txt"
  cat "$out/top-queries.txt" >&2
  local started
  started=$(now)
  psql_exec -c "CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ledger_entries_account_created
                ON ledger_entries (account_id, created_at DESC, id DESC)" >&2
  index_build_s=$(( $(now) - started ))
  log "  index rebuilt in ${index_build_s}s (CONCURRENTLY: transfers kept writing meanwhile)"
  psql_exec -c "EXPLAIN (ANALYZE, BUFFERS) $STATEMENT_QUERY" > "$out/plan-3-index-rebuilt.txt"
}

evidence() {
  local p95
  p95=$(prom_value "histogram_quantile(0.95, sum by (le) (rate(http_server_request_duration_seconds_bucket{route=\"/accounts/{id}/statement\"}[1m] @ $(( t_mitigate - 5 )))))")
  jq --argjson build "$index_build_s" --arg p95 "$p95" --argjson n "$HISTORY_TRANSFERS" \
    '.index_rebuild_s = $build | .statement_p95_s_before_fix = ($p95 | tonumber? // null) | .history_transfers = $n' \
    "$out/result.json" > "$out/tmp" && mv "$out/tmp" "$out/result.json"
}
