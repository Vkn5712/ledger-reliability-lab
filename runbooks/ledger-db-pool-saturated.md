# LedgerDbPoolSaturated

**Meaning:** for 2 minutes there were always requests waiting for one of the 10 pooled database
connections. Requests that wait more than 2 s get `503 database unavailable`.

The pool is rarely too small. Usually connections are held longer than normal because queries
are slow or blocked:

1. *Database pool* panel: `in use` at the pool size with `requests waiting` above zero.
2. What are those connections doing?
   ```bash
   docker compose exec -T postgres psql -U ledger -d ledger -c "
     SELECT state, wait_event_type, wait_event, count(*), max(now() - query_start) AS longest
     FROM pg_stat_activity WHERE application_name = 'ledger-api' GROUP BY 1, 2, 3 ORDER BY 4 DESC;"
   ```
   - `wait_event_type = Lock`: blocked; see [postgres-long-running-transaction](postgres-long-running-transaction.md).
   - `active` with long `query_start`: slow queries; see [ledger-latency-budget-burn](ledger-latency-budget-burn.md).
3. Only raise `DB_POOL_SIZE` when queries are fast and traffic has really grown. Check
   `max_connections` on PostgreSQL first: pool size × replicas must fit under it.
