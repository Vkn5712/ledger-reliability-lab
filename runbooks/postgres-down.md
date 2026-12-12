# PostgresDown

**Meaning:** postgres-exporter cannot connect to PostgreSQL. Every API call that needs the
database (all of them) returns `503 database unavailable` within 2 s. The API stays up, reports
not ready, and recovers without a restart once the database is back.

1. Is the container or pod running?
   ```bash
   docker compose ps postgres          # or: kubectl -n ledger get pod postgres-0
   docker compose logs postgres --tail 50
   ```
2. If it exited, start it:
   ```bash
   docker compose start postgres       # Kubernetes restarts the pod by itself
   ```
   After a crash PostgreSQL replays its write-ahead log before accepting connections. Logs show
   `database system was interrupted`, then `redo done`, then `ready to accept connections`.
   Committed transfers survive; transfers in flight at the crash were rolled back and their
   callers got 503s.
3. If it will not start: disk full (`df -h` on the volume), bad config, or corrupt data
   directory. Do not delete the volume.
4. Check the API came back: `curl localhost:8080/readyz` shows ready, and
   `LedgerErrorBudgetBurnFast` clears within about 5 minutes.
