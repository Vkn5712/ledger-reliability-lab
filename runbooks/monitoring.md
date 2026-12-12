# Monitoring itself: Watchdog, PostgresExporterDown

- **Watchdog** fires all the time on purpose and goes to the `watchdog` receiver every minute.
  If that receiver stops hearing from it, Prometheus, the rules or Alertmanager are broken, and
  no other alert would reach anyone either. In production this is wired to a dead man's switch
  service that pages when the heartbeat stops.
- **PostgresExporterDown:** database metrics are missing, so `PostgresDown` and
  `PostgresLongRunningTransaction` cannot fire. `docker compose logs postgres-exporter`; usually
  wrong credentials in `DATA_SOURCE_NAME` or the exporter cannot resolve the database host.

Useful checks:

```bash
curl -s localhost:9090/api/v1/targets | jq -r '.data.activeTargets[] | [.labels.job, .health, .lastError] | @tsv'
curl -s localhost:9093/api/v2/alerts | jq -r '.[] | [.labels.alertname, .status.state] | @tsv'
curl -s localhost:9095/notifications | jq -r '.[] | [.received_at, .receiver, .status, (.alerts|map(.alertname)|join(","))] | @tsv'
```
