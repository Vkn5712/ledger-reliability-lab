# Postmortem: PostgreSQL crash (game day)

Staged incident: `gameday/run.sh db-outage` killed PostgreSQL with SIGKILL under 20 requests/s.
All times UTC, from CI run [49003420766](https://github.com/Vkn5712/ledger-reliability-lab/actions/runs/49003420766)
(the same scenario passed with near-identical numbers in the run before it).

| | |
|---|---|
| Date | 2026-12-12 |
| User impact | 85 s: every request failed (503) or waited 2 s for it |
| Requests affected | 1,302 failed with 5xx out of 7,030 in the 6-minute window, about 0.5% of the monthly availability budget |
| Detected by | `PostgresDown` page after 40 s; `LedgerErrorBudgetBurnFast` page after 80 s |
| Severity | page |

## Summary

PostgreSQL died without a clean shutdown. The API stayed up, reported not ready, and answered
every request with `503 database unavailable` and `Retry-After`. The on-call fix (start the
database) worked straight away: PostgreSQL replayed its write-ahead log in 0.01 s and the API
was serving again 5 s later, without a restart. No committed transfer was lost.

## Timeline

| Time | Event |
|---|---|
| 17:27:55 | PostgreSQL killed (SIGKILL). API requests start failing with 503 after the 2 s pool timeout |
| 17:28:35 | `PostgresDown` firing (40 s); page delivered 17:28:41 |
| during the outage | `LedgerNotReady` firing in Prometheus. Alertmanager inhibited it: no second page for the same cause |
| 17:29:15 | `LedgerErrorBudgetBurnFast` firing (80 s); runbook step applied: `docker compose start postgres` |
| 17:29:15 | PostgreSQL log: `database system was interrupted` → `automatic recovery in progress` → `redo done ... elapsed: 0.01 s` → `ready to accept connections` |
| 17:29:20 | API healthy again (5 s after the fix); no API restart |
| 17:29:25 | `PostgresDown` cleared |
| 17:33:56 | `LedgerErrorBudgetBurnFast` cleared, about 5 minutes after recovery, as the 5-minute window emptied |

## Root cause

The database process was killed. In this lab that was deliberate; in production the usual
causes are the OOM killer, a node failure, or a disk filling up.

## What went well

- **Fail fast held.** Requests got a clear 503 with `Retry-After` within about 2 s instead of
  hanging, and the API recovered on its own when the database came back: the pool reconnects
  and readiness flips back within its 2 s check.
- **Liveness did not depend on the database**, so nothing restarted the healthy API.
- **One cause, one page:** the inhibition rule kept `LedgerNotReady` off the pager
  (0 `LedgerNotReady` pages in the alert sink).
- **Crash recovery worked as PostgreSQL promises**: committed data survived a SIGKILL.

## What went badly

- **Three pages for one incident.** `PostgresDown`, then the availability burn page, then a
  latency burn page. The latency page fired because failing requests waited the full 2 s pool
  timeout before giving up, so they also counted as slow.
- The slow-burn tickets (6-hour windows) fired too. That is an artifact of the lab: with only a
  few minutes of history the 6-hour window looks like the last few minutes. With real history
  they would stay quiet for an 85-second outage.

## Where we got lucky

The database restarted cleanly. A full disk or a corrupt data directory would have needed far
longer than 85 s, and nothing here (no replica, no backups in the lab) would have shortened it.

## Action items

| Action | Type |
|---|---|
| Fail immediately while the database is known to be down (short-circuit on the readiness result) instead of waiting 2 s per request, so an outage stops counting against the latency SLO | mitigate |
| Inhibit `LedgerLatencyBudgetBurnFast` while `PostgresDown` fires, as already done for `LedgerNotReady` | detect |
| Add a streaming replica and document the failover in the runbook | mitigate |
