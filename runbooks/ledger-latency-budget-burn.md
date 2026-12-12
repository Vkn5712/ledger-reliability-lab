# LedgerLatencyBudgetBurnFast / LedgerLatencyBudgetBurnSlow

**Meaning:** more than the allowed 1% of API requests take longer than 500 ms.

## 1. Which route is slow?

Dashboard panel *p95 latency by route*, or:

```promql
histogram_quantile(0.95, sum by (le, route) (rate(http_server_request_duration_seconds_bucket[5m])))
```

One route slow: usually one query (step 2). Every route slow: the database or the pool (step 3).

## 2. Find the slow query

pg_stat_statements keeps per-query timings:

```bash
docker compose exec -T postgres psql -U ledger -d ledger -c "
  SELECT calls, round(mean_exec_time::numeric, 1) AS mean_ms, round(total_exec_time::numeric) AS total_ms,
         left(regexp_replace(query, '\s+', ' ', 'g'), 100) AS query
  FROM pg_stat_statements ORDER BY total_exec_time DESC LIMIT 10;"
```

PostgreSQL also logs every statement over 500 ms (`log_min_duration_statement=500`):
`docker compose logs postgres --since 10m | grep duration`.

Run the slow statement under `EXPLAIN (ANALYZE, BUFFERS)` with a real id. `Seq Scan` on a big table
where an `Index Scan` is expected means a missing or unusable index:

```bash
docker compose exec -T postgres psql -U ledger -d ledger -c "
  EXPLAIN (ANALYZE, BUFFERS) SELECT transfer_id, amount, created_at FROM ledger_entries
  WHERE account_id = 7 ORDER BY created_at DESC, id DESC LIMIT 20;"
docker compose exec -T postgres psql -U ledger -d ledger -c '\d ledger_entries'
```

## 3. Fix

- **Missing index:** recreate it without locking out writes. `CONCURRENTLY` takes longer, but
  transfers keep working while it builds:
  ```sql
  CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ledger_entries_account_created
      ON ledger_entries (account_id, created_at DESC, id DESC);
  ```
  If it fails halfway it leaves an `INVALID` index: `DROP INDEX CONCURRENTLY` it and run again.
- **Queries waiting on locks:** [postgres-long-running-transaction](postgres-long-running-transaction.md).
- **Pool full:** [ledger-db-pool-saturated](ledger-db-pool-saturated.md).

Then find out how the index went missing (which migration, why review missed it).
