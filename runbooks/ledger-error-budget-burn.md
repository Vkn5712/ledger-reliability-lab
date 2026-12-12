# LedgerErrorBudgetBurnFast / LedgerErrorBudgetBurnSlow

**Meaning:** more API requests are failing with 5xx than the 99.5% availability SLO allows.
Fast = page (2% of the monthly budget gone in an hour). Slow = ticket.

**Impact:** callers see errors. Transfers that fail with 503 did not move money, and the
caller may retry them safely with the same `Idempotency-Key`.

## 1. What is failing?

Grafana, *Ledger API: SLOs and health*: *Requests per second by status* and *Database errors by kind*.

```promql
sum by (route, status) (rate(http_server_request_duration_seconds_count{status=~"5.."}[5m]))
sum by (kind) (rate(ledger_db_errors_total[5m]))
```

The `error` field of 5xx responses, also in the logs, names the cause:

| Error / `kind` | Means | Go to |
|---|---|---|
| `database unavailable` / `unavailable` | no connection: database down, or pool exhausted | `PostgresDown` firing? [postgres-down](postgres-down.md). Otherwise [ledger-db-pool-saturated](ledger-db-pool-saturated.md) |
| `database timeout` / `timeout` | statement ran past 3 s | locks: [postgres-long-running-transaction](postgres-long-running-transaction.md); slow query: [ledger-latency-budget-burn](ledger-latency-budget-burn.md) |
| `database lock not available` / `lock` | lock wait gave up | [postgres-long-running-transaction](postgres-long-running-transaction.md) |
| `internal error` / `other` | bug or unexpected data | step 2 |

```bash
docker compose logs ledger --since 10m | grep '"status":5' | jq -r '[.ts,.route,.status,.error] | @tsv' | sort | uniq -c -f1
```

## 2. Did something change?

A deploy (`ledger_build_info` changed version), a migration, or a config change in the last hour?
If so, roll it back first and investigate after.

## 3. After the fix

- The fast alert clears about 5 minutes after errors stop (its 5-minute window empties).
- Note how much budget went: *Availability budget left (30 days)* on the dashboard.
- Write a postmortem from [the template](../postmortems/TEMPLATE.md).
