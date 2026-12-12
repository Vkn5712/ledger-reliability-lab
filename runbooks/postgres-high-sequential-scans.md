# PostgresHighSequentialScans

**Meaning:** queries are reading a table from end to end over a million rows a second. That
almost always means an index is missing, invalid, or not usable by the query (a new filter, a
function on the column, a type mismatch).

It is a ticket, not a page: the database is doing far more work than it should, but users may
not notice yet. Check the latency SLO panel; if `LedgerLatencyBudgetBurn*` is firing too, follow
[ledger-latency-budget-burn](ledger-latency-budget-burn.md) first.

## 1. Which table, which query?

The alert names the table. pg_stat_statements names the query:

```bash
docker compose exec -T postgres psql -U ledger -d ledger -c "
  SELECT calls, round(mean_exec_time::numeric, 1) AS mean_ms, round(total_exec_time::numeric) AS total_ms,
         left(regexp_replace(query, '\s+', ' ', 'g'), 100) AS query
  FROM pg_stat_statements ORDER BY total_exec_time DESC LIMIT 10;"
```

## 2. Confirm with the plan

```bash
docker compose exec -T postgres psql -U ledger -d ledger -c "
  EXPLAIN (ANALYZE, BUFFERS) SELECT transfer_id, amount, created_at FROM ledger_entries
  WHERE account_id = 7 ORDER BY created_at DESC, id DESC LIMIT 20;"
docker compose exec -T postgres psql -U ledger -d ledger -c '\d ledger_entries'
docker compose exec -T postgres psql -U ledger -d ledger -c "
  SELECT indexrelid::regclass, indisvalid FROM pg_index WHERE indrelid = 'ledger_entries'::regclass;"
```

`Parallel Seq Scan on ledger_entries ... Rows Removed by Filter: 2850000` where an `Index Scan`
was expected confirms it. An index with `indisvalid = false` is left over from a failed
`CREATE INDEX CONCURRENTLY`: drop it and build it again.

## 3. Fix

```sql
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ledger_entries_account_created
    ON ledger_entries (account_id, created_at DESC, id DESC);
```

`CONCURRENTLY` lets transfers keep writing while it builds. Then find the migration that dropped
it, and add a check to CI that the schema still has the indexes the queries need.
