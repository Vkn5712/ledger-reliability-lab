# LedgerNotReady

**Meaning:** the black-box probe of `/readyz` has failed for a minute. A load balancer (or
Kubernetes) sends this replica no traffic.

Alertmanager suppresses this alert while `PostgresDown` fires, because then the database is the
cause and has its own page.

1. Ask it why: `curl -s localhost:8081/readyz` returns the reason:
   - `schema not ready`: start-up migration has not finished. Check
     `docker compose logs ledger | grep schema_` for repeated `schema_migration_failed`.
   - `database unavailable`: the replica cannot open a connection to PostgreSQL. Check
     credentials and network; if PostgreSQL is down, see [postgres-down](postgres-down.md).
   - `shutting down`: it got SIGTERM; normal during a deploy, not if it stays that way.
2. Readiness opens its own connection instead of using the pool, so a busy pool does not make
   replicas unready. A failing readiness check therefore means the database is unreachable, not
   just slow.
