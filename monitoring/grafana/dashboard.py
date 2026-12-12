"""Builds dashboards/ledger-slo.json. Edit this file, not the JSON: python monitoring/grafana/dashboard.py"""
import json
from pathlib import Path

DS = {"type": "prometheus", "uid": "prometheus"}
API = 'http_server_request_duration_seconds{suffix}{{job="ledger"{extra}}}'
panels = []


def q(expr, legend="", ref="A"):
    return {"refId": ref, "datasource": DS, "expr": expr, "legendFormat": legend}


def stat(title, x, expr, unit, steps, w=4, desc="", mappings=None, decimals=None):
    d = {"unit": unit, "thresholds": {"mode": "absolute", "steps": steps}, "mappings": mappings or []}
    if decimals is not None:
        d["decimals"] = decimals
    panels.append({
        "type": "stat", "title": title, "description": desc, "datasource": DS,
        "gridPos": {"x": x, "y": 0, "w": w, "h": 4},
        "targets": [q(expr)],
        "fieldConfig": {"defaults": d, "overrides": []},
        "options": {"reduceOptions": {"calcs": ["lastNotNull"], "fields": "", "values": False},
                    "colorMode": "background", "graphMode": "none", "textMode": "value", "justifyMode": "center"},
    })


def series(title, x, y, w, targets, unit="short", threshold=None, desc="", stack=False, h=8):
    custom = {"lineWidth": 1, "fillOpacity": 10, "showPoints": "never", "spanNulls": False}
    steps = [{"color": "green", "value": None}]
    if threshold is not None:
        steps.append({"color": "red", "value": threshold})
        custom["thresholdsStyle"] = {"mode": "dashed"}
    if stack:
        custom["stacking"] = {"mode": "normal", "group": "A"}
    panels.append({
        "type": "timeseries", "title": title, "description": desc, "datasource": DS,
        "gridPos": {"x": x, "y": y, "w": w, "h": h},
        "targets": [q(e, l, chr(65 + i)) for i, (e, l) in enumerate(targets)],
        "fieldConfig": {"defaults": {"unit": unit, "custom": custom,
                                     "thresholds": {"mode": "absolute", "steps": steps}}, "overrides": []},
        "options": {"legend": {"displayMode": "list", "placement": "bottom"}, "tooltip": {"mode": "multi", "sort": "desc"}},
    })


count = API.format(suffix="_count", extra="")
errors = API.format(suffix="_count", extra=',status=~"5.."')
fast = API.format(suffix="_bucket", extra=',le="0.5"')
bucket = API.format(suffix="_bucket", extra="")
RED_GREEN = lambda v: [{"color": "red", "value": None}, {"color": "green", "value": v}]

# Row 1: the numbers an on-call engineer checks first.
stat("Availability, last hour", 0, "1 - ledger:error_ratio:rate1h", "percentunit", RED_GREEN(0.995),
     desc="Share of API requests without a 5xx. SLO: 99.5%.", decimals=2)
stat("Requests within 500 ms, last hour", 4, "1 - ledger:slow_ratio:rate1h", "percentunit", RED_GREEN(0.99),
     desc="Share of API requests answered within 500 ms. SLO: 99%.", decimals=2)
stat("Availability budget left (30 days)", 8,
     f"1 - ((sum(increase({errors}[30d])) or vector(0)) / sum(increase({count}[30d]))) / 0.005",
     "percentunit", [{"color": "red", "value": None}, {"color": "orange", "value": 0.25}, {"color": "green", "value": 0.5}],
     desc="How much of the month's 0.5% failure allowance is still unspent.", decimals=1)
stat("Latency budget left (30 days)", 12,
     f"1 - (1 - sum(increase({fast}[30d])) / sum(increase({count}[30d]))) / 0.01",
     "percentunit", [{"color": "red", "value": None}, {"color": "orange", "value": 0.25}, {"color": "green", "value": 0.5}],
     desc="How much of the month's 1% slow-request allowance is still unspent.", decimals=1)
stat("Ready", 16, "min(ledger_ready)", "none", RED_GREEN(1),
     mappings=[{"type": "value", "options": {"0": {"text": "NOT READY"}, "1": {"text": "READY"}}}])
stat("Alerts firing", 20, 'count(ALERTS{alertstate="firing",severity!="none"}) or vector(0)', "none",
     [{"color": "green", "value": None}, {"color": "red", "value": 1}])

# Row 2: traffic and latency.
series("Requests per second by status", 0, 4, 12,
       [(f"sum by (status) (rate({count}[1m]))", "{{status}}")], unit="reqps", stack=True)
series("Latency percentiles (all API routes)", 12, 4, 12, [
    (f"histogram_quantile(0.50, sum by (le) (rate({bucket}[1m])))", "p50"),
    (f"histogram_quantile(0.95, sum by (le) (rate({bucket}[1m])))", "p95"),
    (f"histogram_quantile(0.99, sum by (le) (rate({bucket}[1m])))", "p99"),
], unit="s", threshold=0.5, desc="Dashed line: the 500 ms latency SLO threshold.")

# Row 3: SLO burn and where the time goes.
series("Error budget burn rate", 0, 12, 12, [
    ("ledger:error_ratio:rate5m / 0.005", "availability, 5m"),
    ("ledger:error_ratio:rate1h / 0.005", "availability, 1h"),
    ("ledger:slow_ratio:rate5m / 0.01", "latency, 5m"),
    ("ledger:slow_ratio:rate1h / 0.01", "latency, 1h"),
], threshold=14.4, desc="1 = spending the budget exactly as fast as allowed. Pages when both the 5m and 1h lines of one SLO are above 14.4 (dashed).")
series("p95 latency by route", 12, 12, 12,
       [(f"histogram_quantile(0.95, sum by (le, route) (rate({bucket}[1m])))", "{{route}}")], unit="s", threshold=0.5)

# Row 4: inside the service.
series("Database pool", 0, 20, 8, [
    ('ledger_db_pool_connections{state="active"}', "in use"),
    ('ledger_db_pool_connections{state="idle"}', "idle"),
    ('ledger_db_pool_connections{state="pending"}', "requests waiting"),
    ('ledger_db_pool_connections{state="max"}', "pool size"),
], desc="Requests waiting above zero for long means the database is slow or locked.")
series("Database errors by kind", 8, 20, 8,
       [("sum by (kind) (rate(ledger_db_errors_total[1m])) > 0", "{{kind}}")], unit="ops")
series("Transfers by outcome", 16, 20, 8,
       [("sum by (outcome) (rate(ledger_transfers_total[1m]))", "{{outcome}}")], unit="ops", stack=True)

# Row 5: PostgreSQL and the outside view.
series("PostgreSQL connections by state", 0, 28, 8, [
    ('sum by (state) (pg_stat_activity_count{datname="ledger"}) > 0', "{{state}}"),
    ("pg_up", "pg_up"),
])
series("Oldest open transaction", 8, 28, 8,
       [('max(pg_stat_activity_max_tx_duration{datname="ledger"})', "age")], unit="s", threshold=60,
       desc="Alert PostgresLongRunningTransaction fires above 60 s (dashed).")
series("Readiness probe (black-box)", 16, 28, 8, [
    ('probe_success{job="blackbox-readyz"}', "up"),
    ('probe_duration_seconds{job="blackbox-readyz"}', "probe time (s)"),
])
series("JVM heap used", 0, 36, 12, [('sum(jvm_memory_used_bytes{job="ledger",area="heap"})', "heap used"),
                                    ('sum(jvm_memory_max_bytes{job="ledger",area="heap"})', "heap max")], unit="bytes")
series("Scrape health", 12, 36, 12, [("up", "{{job}}")], desc="1 = Prometheus can reach the target.")

for i, p in enumerate(panels, start=1):
    p["id"] = i

dashboard = {
    "uid": "ledger-slo", "title": "Ledger API: SLOs and health", "tags": ["ledger", "slo"],
    "timezone": "browser", "schemaVersion": 39, "version": 1, "editable": False,
    "refresh": "10s", "time": {"from": "now-30m", "to": "now"},
    "annotations": {"list": [{"builtIn": 1, "datasource": {"type": "grafana", "uid": "-- Grafana --"},
                              "enable": True, "hide": True, "name": "Annotations & Alerts", "type": "dashboard"}]},
    "panels": panels,
}
out = Path(__file__).parent / "dashboards" / "ledger-slo.json"
out.write_text(json.dumps(dashboard, indent=2) + "\n", newline="\n")
print(f"wrote {out} with {len(panels)} panels")
