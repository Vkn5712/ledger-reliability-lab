# Ledger reliability lab

[![reliability](https://github.com/Vkn5712/ledger-reliability-lab/actions/workflows/reliability.yml/badge.svg)](https://github.com/Vkn5712/ledger-reliability-lab/actions/workflows/reliability.yml)

A payments ledger API run the way an SRE team would run it: SLOs with burn-rate alerts,
dashboards, runbooks, and **game days that break it on purpose in CI** and check that the
monitoring notices, the runbook fix works, and the alerts clear. Postmortems are written from
those runs. The same service is deployed to Kubernetes (kind) and checked for zero-downtime
rollouts, self-healing and database restarts.

```
            k6 load (20 req/s)
                  │
        ┌─────────▼──────────┐   :8081 /metrics /healthz /readyz   ┌────────────┐   ┌──────────────┐
        │ ledger API (Java)  ├────────────────────────────────────►│ Prometheus ├──►│ Alertmanager │
        │ :8080 API          │                                      │ SLO rules  │   │ page/ticket  │
        └─────────┬──────────┘   blackbox probe ──► /readyz          └─────┬──────┘   └──────┬───────┘
                  │ JDBC pool                                               │                 │
        ┌─────────▼──────────┐   postgres-exporter ───────────────────────►│          alert sink
        │ PostgreSQL 17      │                                              ▼          (stands in for
        └────────────────────┘                                          Grafana          a pager)
```

## What is in it

| Area | What | Where |
|---|---|---|
| Service | Ledger API (accounts, idempotent transfers, statements) on PostgreSQL. Bounded connection pool, 3 s statement timeout, 503 + `Retry-After` within 2 s when the database is down, JSON logs with request ids, graceful shutdown, schema migration guarded by an advisory lock | [`src/main`](src/main/java/com/vknair/ledger) |
| Metrics | Latency histogram by route template (bounded labels), transfers by outcome, database errors by kind, pool usage, JVM. Served on a **separate management port** | [`Metrics.java`](src/main/java/com/vknair/ledger/Metrics.java) |
| SLOs | Availability 99.5% and latency 99% under 500 ms over 30 days; error budget policy | [`SLO.md`](SLO.md) |
| Alerting | Multi-window, multi-burn-rate alerts (Google SRE Workbook), cause alerts for PostgreSQL, a Watchdog heartbeat, routing by severity, inhibition | [`monitoring/prometheus/rules`](monitoring/prometheus/rules), [`alertmanager.yml`](monitoring/alertmanager/alertmanager.yml) |
| Alert tests | `promtool` unit tests: healthy traffic stays quiet, a short blip does not page, real burns page at the expected minute and clear after recovery | [`alerts.test.yml`](monitoring/prometheus/tests/alerts.test.yml) |
| Dashboard | Grafana, provisioned from a Python generator (dashboards as code) | [`dashboard.py`](monitoring/grafana/dashboard.py) |
| Game days | Scripted failure injection under load, in CI: PostgreSQL crash, lock held by a migration, dropped index | [`gameday/`](gameday) |
| Runbooks | One per alert, with the exact commands | [`runbooks/`](runbooks) |
| Postmortems | Blameless write-ups of the game days, including the ones that failed | [`postmortems/`](postmortems) |
| Kubernetes | Deployment with startup/liveness/readiness probes, `maxUnavailable: 0`, preStop drain, PodDisruptionBudget, non-root read-only container; StatefulSet for PostgreSQL | [`k8s/`](k8s) |
| Resilience checks | Rolling restart under load with **zero failed requests**, pod deletion, database restart without API restarts | [`k8s/tests/resilience.sh`](k8s/tests/resilience.sh) |

## Game day results

From CI run [49003420766](https://github.com/Vkn5712/ledger-reliability-lab/actions/runs/49003420766),
20 requests/s of steady load, after a 2-minute quiet baseline in which no alert may fire. The fix
in each case is the runbook step, run by the script.

| Game day | Detected | Fix | Recovered | User impact | Postmortem |
|---|---|---|---|---|---|
| PostgreSQL killed (SIGKILL) | `PostgresDown` page at 40 s, availability burn page at 80 s | start PostgreSQL (crash recovery took 0.01 s) | 5 s after the fix, no API restart | 1,302 requests failed (503) | [postgres-crash](postmortems/2026-12-12-postgres-crash.md) |
| Migration holds `ACCESS EXCLUSIVE` on `accounts` | availability burn page at 85 s, latency page and long-transaction ticket at 105 s | find the blocker with `pg_blocking_pids`, `pg_terminate_backend` | 1 s after the fix | 1,169 requests failed | [lock-contention](postmortems/2026-12-12-lock-contention.md) |
| Index behind the statement query dropped | `PostgresHighSequentialScans` ticket at 146 s, **no page** (by design) | `CREATE INDEX CONCURRENTLY` (3 s) | at once | none: statement p95 180 ms, inside the SLO | [missing-index](postmortems/2026-12-12-missing-index.md) |

Two of these failed the first time, and both failures taught something:

- **Lock contention, first run:** 97% of requests failed and the SLO alerts never fired. `/metrics`
  shared the API's thread pool, so scrapes timed out with the API, and postgres-exporter's queries
  queued behind the same lock. The pager got "ledger down", which pointed at the wrong component.
  Fixed with a management port and an exporter lock timeout; the second run paged correctly.
- **Missing index, first run:** expected a latency page, got none, because the slower query
  (about 75 ms) was still well inside the 500 ms SLO. The game day was wrong, not the SLO; it now
  expects a database ticket and checks that nobody was paged.

## Design decisions worth asking about

- **Liveness never checks the database; readiness does.** Restarting the API does not fix a
  database outage, and restarting every replica at once makes it worse. The Kubernetes check
  deletes the PostgreSQL pod and asserts the API replicas go not-ready, come back by themselves,
  and are restarted zero times.
- **Readiness opens its own connection instead of borrowing from the pool.** Otherwise a burst of
  slow queries that fills the pool would mark every replica not ready at once and a load balancer
  would turn a slowdown into a full outage. Unit test: `PoolSaturationTest`.
- **Health checks and metrics have their own port and threads.** Found by the first lock-contention
  game day, when they shared the API's threads and monitoring went blind mid-incident (see the
  [postmortem](postmortems/2026-12-12-lock-contention.md)). Unit test: `ManagementPortTest`.
- **Fail fast.** The pool gives up after 2 s and statements after 3 s, so an outage becomes quick
  503s with `Retry-After` instead of piled-up threads. Transfers carry an `Idempotency-Key`, so
  clients can retry safely.
- **Recording rules and the alerts that read them share a rule group**, so an alert never reads a
  value from the previous evaluation. The `promtool` tests were non-deterministic until this changed.
- **Burn-rate alerts page on what users feel; cause alerts open tickets.** A missing index took a
  query from 0.16 ms to 75 ms but stayed inside the SLO, so it raises a ticket, not a page.

## Run it

Needs Docker. The first build takes a few minutes.

```bash
docker compose up -d --build --wait
docker compose --profile load up -d k6        # steady traffic
# Grafana    http://localhost:3000  (dashboard "Ledger API: SLOs and health")
# Prometheus http://localhost:9090   Alertmanager http://localhost:9093
# API        http://localhost:8080   management http://localhost:8081/metrics

gameday/run.sh db-outage                      # or lock-contention, missing-index (needs curl and jq)
./gradlew test                                # unit tests (JDK 21)
```

Kubernetes (kind):

```bash
kind create cluster --name lab
docker build -t ledger:local . && kind load docker-image ledger:local --name lab
kubectl apply -k k8s && k8s/tests/resilience.sh
```

## CI

[`reliability.yml`](.github/workflows/reliability.yml): unit tests and image build; config checks
(ShellCheck, `promtool check` and rule unit tests, `amtool`, kubeconform against the Kubernetes
schemas, the dashboard JSON matches its generator); the three game days in parallel; the
Kubernetes resilience checks on kind. Each game day uploads its results, logs, query plans and
the notifications the "pager" received.

## License

MIT
