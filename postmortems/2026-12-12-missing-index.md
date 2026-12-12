# Postmortem: index dropped by a bad migration (game day)

Staged incident: `gameday/run.sh missing-index` loaded 1.5 million historical transfers (3 million
ledger entries), then dropped `idx_ledger_entries_account_created`, the index behind
`GET /accounts/{id}/statement`, under 20 requests/s (a quarter of them statements). It was run
twice; **the first run showed the game day's expectation was wrong**. All times UTC.

| | First run ([49001508054](https://github.com/Vkn5712/ledger-reliability-lab/actions/runs/49001508054)) | Second run ([49003420766](https://github.com/Vkn5712/ledger-reliability-lab/actions/runs/49003420766)) |
|---|---|---|
| Expected | `LedgerLatencyBudgetBurnFast` page | `PostgresHighSequentialScans` ticket, and no page |
| Got | no alert in 8 minutes (game day failed) | ticket after 146 s, no page (passed) |
| Requests failed or over 500 ms | 0 of 9,721 | 0 of 8,611 |

## Summary

Without the index, every statement call read the whole 3-million-row table. `EXPLAIN ANALYZE`
from the second run:

| | Plan | Execution time |
|---|---|---|
| With the index | `Index Scan using idx_ledger_entries_account_created` | 0.16 ms |
| Index dropped | `Parallel Seq Scan on ledger_entries`, 950,000 rows removed by filter per worker | 74.8 ms |
| Index rebuilt | `Index Scan using idx_ledger_entries_account_created` | 0.11 ms |

Under load the query averaged 43.6 ms over 1,351 calls (pg_stat_statements), and the
statement endpoint's p95 was 180 ms just before the fix: about 470 times slower per query, but
well inside the 500 ms SLO. **No user would have noticed, so the latency page correctly stayed
quiet.** The game day first expected a page; the SLO was right and the game day was wrong.

The useful signal was on the database side: millions of rows a second read by sequential scans
of one table. The new `PostgresHighSequentialScans` ticket alert fires on that
(over 1 million rows/s for 2 minutes), and the game day now also checks that nobody was paged.

## Timeline: second run

| Time | Event |
|---|---|
| before 17:29 | Seeding 1.5 M transfers; the 127 s bulk insert trips `PostgresLongRunningTransaction` (ticket 17:28:36, resolved 17:29:06) |
| 17:31:02 | Index dropped |
| 17:33:28 | `PostgresHighSequentialScans` firing (146 s); ticket 17:33:36 |
| 17:33:28 | Runbook: pg_stat_statements points at the statement query, `EXPLAIN` shows the sequential scan, `CREATE INDEX CONCURRENTLY` rebuilds the index in 3 s while transfers keep writing |
| 17:38:12 | Ticket cleared |

## What went well

- The SLO did its job: it paged on user pain, not on a regression users could not feel.
- pg_stat_statements plus `EXPLAIN (ANALYZE, BUFFERS)` found the cause in two queries.
- `CREATE INDEX CONCURRENTLY` fixed it without blocking writes.

## What went badly

- The first version of the game day assumed "30 times slower" meant "users hurt". At this data
  size it did not. Fixing the expectation, not tuning the data until it paged, was the right call.
- `PostgresLongRunningTransaction` also fired on the seed's own 127 s bulk insert. Correct, but
  noisy for planned maintenance.

## Where we got lucky

The table holds 3 million rows. At ten times the size, or on a busier database, the same
missing index would have breached the SLO, with the alert arriving minutes after users noticed.

## Action items

| Action | Type |
|---|---|
| CI check that the indexes the queries rely on exist after migrations (compare `pg_indexes` with a list) | prevent |
| Silence or label long-running-transaction alerts for planned maintenance windows | detect |
| Track per-query mean time from pg_stat_statements on the dashboard | detect |
