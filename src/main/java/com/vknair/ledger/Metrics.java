package com.vknair.ledger;

import io.prometheus.metrics.core.metrics.Counter;
import io.prometheus.metrics.core.metrics.GaugeWithCallback;
import io.prometheus.metrics.core.metrics.Histogram;
import io.prometheus.metrics.core.metrics.Info;
import io.prometheus.metrics.instrumentation.jvm.JvmMetrics;
import io.prometheus.metrics.model.registry.PrometheusRegistry;

import java.util.function.BooleanSupplier;

/** Everything the service exposes on /metrics. */
final class Metrics {

    /**
     * Bucket bounds in seconds. 0.5 must stay: the latency SLO counts requests at or under 500 ms
     * from the le="0.5" bucket.
     */
    static final double[] LATENCY_BUCKETS = {0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1, 2.5, 5, 10};

    final PrometheusRegistry registry = new PrometheusRegistry();

    /** Every API request (not /metrics or the health checks), by method, route template and status. */
    final Histogram requests = Histogram.builder()
            .name("http_server_request_duration_seconds")
            .help("Time to answer an API request")
            .labelNames("method", "route", "status")
            .classicOnly()
            .classicUpperBounds(LATENCY_BUCKETS)
            .register(registry);

    final Counter transfers = Counter.builder()
            .name("ledger_transfers_total")
            .help("Transfer requests by outcome: completed, rejected (insufficient funds), replayed (same Idempotency-Key)")
            .labelNames("outcome")
            .register(registry);

    final Counter dbErrors = Counter.builder()
            .name("ledger_db_errors_total")
            .help("Database errors by kind: unavailable, timeout, lock, conflict, other")
            .labelNames("kind")
            .register(registry);

    Metrics(Database db, BooleanSupplier ready, String version) {
        GaugeWithCallback.builder()
                .name("ledger_db_pool_connections")
                .help("Connections in the database pool by state; pending counts threads waiting for one")
                .labelNames("state")
                .callback(cb -> {
                    int[] stats = db.poolStats();
                    cb.call(stats[0], "active");
                    cb.call(stats[1], "idle");
                    cb.call(stats[2], "pending");
                    cb.call(stats[3], "max");
                })
                .register(registry);
        GaugeWithCallback.builder()
                .name("ledger_ready")
                .help("1 when /readyz would answer 200, from the last check")
                .callback(cb -> cb.call(ready.getAsBoolean() ? 1 : 0))
                .register(registry);
        Info info = Info.builder()
                .name("ledger_build_info")
                .help("Version of the running service")
                .labelNames("version")
                .register(registry);
        info.setLabelValues(version);
        JvmMetrics.builder().register(registry);
        // Zero the counters so rate() works from the first scrape.
        for (String outcome : new String[]{"completed", "rejected", "replayed"}) {
            transfers.labelValues(outcome);
        }
        for (DbFailure kind : DbFailure.values()) {
            dbErrors.labelValues(kind.metricLabel());
        }
    }
}
