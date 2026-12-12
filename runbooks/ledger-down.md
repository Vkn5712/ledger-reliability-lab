# LedgerDown

**Meaning:** Prometheus has not been able to scrape `/metrics` (management port 8081) for a
minute: the process is down, crash-looping, unreachable, or so starved it cannot answer even on
its management threads. The SLO alerts cannot see this (no requests are recorded
when nothing answers), which is why this alert exists.

1. Is it running?
   ```bash
   docker compose ps ledger            # or: kubectl -n ledger get pods -l app=ledger
   docker compose logs ledger --tail 100
   ```
2. Look for `ExitOnOutOfMemoryError` / `OutOfMemoryError` (raise `mem_limit` or find the leak:
   *JVM heap used* panel), a port clash, or a bad config value at start-up.
3. In Kubernetes: `kubectl -n ledger describe pod <pod>`. `CrashLoopBackOff` with `OOMKilled`
   means the memory limit; failing liveness means the process hung (take a thread dump first:
   `kubectl -n ledger exec <pod> -- jcmd 1 Thread.print`).
4. Restart: `docker compose up -d ledger`. Roll back if a deploy just went out.
