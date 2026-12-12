# Service level objectives: ledger API

## What users need

Callers move money and read balances. They need two things: the request works, and it comes back
fast enough that a checkout page or a payout job does not time out.

## SLIs

Both are measured at the service, from the `http_server_request_duration_seconds` histogram.
Only API routes are counted; `/metrics`, `/healthz` and `/readyz` are left out of the histogram.

| SLI | Good event | Valid events | PromQL (recorded as) |
|---|---|---|---|
| Availability | response is not 5xx | all API requests | `ledger:error_ratio:rate<window>` = 5xx / all |
| Latency | answered within 500 ms (`le="0.5"` bucket) | all API requests | `ledger:slow_ratio:rate<window>` = (all - fast) / all |

4xx answers (bad input, insufficient funds) count as good: the service did its job.

## SLOs (30-day rolling window)

| SLO | Target | Error budget | Budget in requests at 20 req/s |
|---|---|---|---|
| Availability | 99.5% | 0.5% | about 259,000 failed requests a month |
| Latency | 99% within 500 ms | 1% | about 518,000 slow requests a month |

## Alerting: multi-window burn rates

Burn rate is how fast the budget is being spent: 1 means it lasts exactly 30 days, 10 means it
lasts 3 days. Alerts follow the multi-window, multi-burn-rate approach in chapter 5 of Google's
*The Site Reliability Workbook*:

| Alert | Burn rate | Long window | Short window | Budget used when it fires | Severity |
|---|---|---|---|---|---|
| `...BudgetBurnFast` | 14.4 | 1 h | 5 m | 2% | page |
| `...BudgetBurnSlow` | 6 | 6 h | 30 m | 5% | ticket |

- The **long window** keeps one bad minute from paging anyone.
- The **short window** clears the alert within about 5 minutes of the fix, instead of an hour.
- Thresholds: availability pages above 14.4 × 0.5% = **7.2%** errors; latency pages above
  14.4 × 1% = **14.4%** slow requests.

How long detection takes depends on how bad it is. After hours of healthy traffic, with the
1-hour window having to catch up:

| What breaks | Burn rate | Page after about |
|---|---|---|
| Everything fails (database down) | 200 | 1-2 minutes |
| Half of requests fail | 100 | 8 minutes |
| A quarter of requests are slow | 25 | 35 minutes |
| 1% of requests fail | 2 | never pages; slow-burn ticket after hours |

The rule unit tests in `monitoring/prometheus/tests/alerts.test.yml` check these timings.

The `for:` clauses are shorter than production would use (1 minute for pages) so game days fit in
a CI job.

## Cause alerts alongside the SLO alerts

SLO alerts say users are hurting. These say where to look:

| Alert | Fires when | Severity |
|---|---|---|
| `LedgerDown` | Prometheus cannot scrape the API for 1 m | page |
| `LedgerNotReady` | black-box `/readyz` probe fails for 1 m | page (inhibited while `PostgresDown` fires) |
| `PostgresDown` | `pg_up == 0` for 30 s | page |
| `PostgresLongRunningTransaction` | a transaction open over 60 s | ticket |
| `PostgresHighSequentialScans` | a table read end to end over 1M rows/s for 2 m (missing index) | ticket |
| `LedgerDbPoolSaturated` | requests waiting for a DB connection for 2 m straight | ticket |
| `PostgresExporterDown` | database metrics missing for 2 m | ticket |
| `Watchdog` | always; proves the alert pipeline works end to end | heartbeat |

## Error budget policy

- **Budget left:** ship normally.
- **Under 50% left:** releases need a rollback plan written down; spend time on the top cause from
  the postmortems.
- **Budget gone:** freeze feature releases until the 30-day availability is back above 99.5%.
  Reliability fixes and security patches still ship.
- Every page gets a postmortem. Game day postmortems live in `postmortems/`.
