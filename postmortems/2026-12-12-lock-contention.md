# Postmortem: a migration's lock took down the API, and monitoring went blind (game day)

Staged incident: `gameday/run.sh lock-contention` opened a transaction that took
`LOCK TABLE accounts IN ACCESS EXCLUSIVE MODE` and kept it, as a careless migration would.
It was run twice. **The first run failed and found a real gap in the monitoring**; the second
run, after the fix, passed. All times UTC.

| | First run ([49001508054](https://github.com/Vkn5712/ledger-reliability-lab/actions/runs/49001508054)) | Second run ([49003420766](https://github.com/Vkn5712/ledger-reliability-lab/actions/runs/49003420766)) |
|---|---|---|
| Lock held for | 8 min 2 s (the game day's 8-minute detection limit ran out) | 1 min 45 s |
| Requests failed | 5,397 of 5,545 (97%) | 1,169 of 6,819 in the 6-minute window |
| First page | 88 s, but `LedgerNotReady` and then `LedgerDown`: the wrong alerts | 85 s, `LedgerErrorBudgetBurnFast` |
| SLO burn alerts | **never fired** | availability 85 s, latency 105 s |
| `PostgresLongRunningTransaction` | **never fired** | 105 s (ticket) |

## Summary

Every balance read and transfer needs the `accounts` table, so they all queued behind the lock
until the 3 s statement timeout cancelled them, and the 10-connection pool filled with waiting
queries (22 requests waiting for a connection at the peak).

In the first run, the alerts that would have explained this never fired. The pager got
"not ready" and "ledger down", which point at the API process, which was fine. The cause was
in two places:

1. `/metrics` and the health checks were served by the **same 32 threads as the API**. All of
   them were stuck behind the lock, so Prometheus scrapes timed out, the SLO recording rules had
   no data, and the burn-rate alerts could not fire. The black-box readiness probe timed out the
   same way, hence `LedgerNotReady`, and failed scrapes produced `LedgerDown`.
2. **postgres-exporter's own queries** (table sizes) need a lock on `accounts` too and queued
   behind the migration, so database metrics disappeared (`PostgresExporterDown`), including the
   long-transaction metric that names the cause.

Monitoring went blind exactly when it was needed.

## Timeline: first run

| Time | Event |
|---|---|
| 17:09:43 | Migration takes the exclusive lock. PostgreSQL logs `still waiting for AccessShareLock on relation 16423` from 17:09:45 |
| 17:11:11 | Page: `LedgerNotReady` (88 s) |
| 17:11:16 | Page: `LedgerDown` (93 s). The process is running; its threads are all blocked |
| 17:12:01 | Ticket: `PostgresExporterDown` |
| 17:17:45 | Detection limit reached. Runbook query finds the blocker: pid 615, `gameday-migration`, transaction age 8:01, 22 queries waiting. Terminated with `pg_terminate_backend` |
| 17:17:45 | API healthy at once |

PostgreSQL logged 1,800 lock waits over a second and cancelled 1,600 statements for timeout.

## Timeline: second run, after the fix

| Time | Event |
|---|---|
| 17:28:05 | Migration takes the exclusive lock |
| 17:29:30 | `LedgerErrorBudgetBurnFast` firing (85 s); page 17:29:38 |
| 17:29:50 | `LedgerLatencyBudgetBurnFast` and `PostgresLongRunningTransaction` firing (105 s); ticket 17:29:51, page 17:29:58 |
| 17:29:50 | Runbook step: blocker pid 614, `gameday-migration`, age 1:45, 10 queries waiting. Terminated |
| 17:29:51 | API healthy (1 s after the fix) |
| 17:34:21 | All three alerts cleared |

`LedgerDown` and `LedgerNotReady` did not fire this time: the replica was reachable and its
database answered; it was the table that was locked.

## Root cause

A transaction held an `ACCESS EXCLUSIVE` lock on a table every request needs, and nothing made it
give up. The blind spot that hid it came from serving metrics and health checks on the request
thread pool, and from an exporter with no lock timeout.

## What went well

- The 3 s statement timeout kept requests from hanging forever: callers got 503s with
  `Retry-After`, and the pool recovered by itself the moment the lock was gone.
- The runbook query found the blocker by name in one step, and terminating it fixed everything
  within a second.
- Running the game day before a real incident found the blind spot.

## What went badly

- First run: the pages pointed at the wrong component, and the alerts that named the cause were
  silent for 8 minutes.
- The second run still dropped about 1,170 requests: 85 s to page plus the fix. Paging cannot
  prevent this; only the migration itself can.

## Fixes made

| Fix | Where |
|---|---|
| Health checks and `/metrics` moved to a management port (8081) with its own 4 threads; Prometheus, the probe, Docker and Kubernetes use it | [`LedgerServer.java`](../src/main/java/com/vknair/ledger/LedgerServer.java) |
| Regression test: block every API thread and check `/metrics` and `/readyz` still answer within a second | [`ManagementPortTest`](../src/test/java/com/vknair/ledger/ManagementPortTest.java) |
| postgres-exporter connects with `lock_timeout=1000` and `statement_timeout=4000`, so a blocked collector query fails alone instead of hanging the scrape | [`docker-compose.yml`](../docker-compose.yml) |

## Action items still open

| Action | Type |
|---|---|
| Migrations set `lock_timeout` (for example 2 s) and retry, instead of queueing in front of traffic | prevent |
| Alert on `pg_exporter_last_scrape_error` and on scrape duration near the timeout, not only on `up == 0` | detect |
| Page text for `LedgerDown`: "check whether the process is running before assuming it crashed" | detect |
