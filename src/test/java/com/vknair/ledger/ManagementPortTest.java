package com.vknair.ledger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Regression test for the lock-contention game day: with every API thread stuck waiting for the
 * database, /metrics and the health checks must still answer, or monitoring goes blind.
 */
class ManagementPortTest {

    private static TestServer api;

    @BeforeAll
    static void start() throws Exception {
        api = TestServer.withH2();
        api.awaitReady();
    }

    @AfterAll
    static void stop() {
        api.close();
    }

    @Test
    void healthAndMetricsAreOnlyOnTheManagementPort() throws Exception {
        assertThat(api.getOnPort(api.server.port(), "/metrics").statusCode()).isEqualTo(404);
        assertThat(api.getOnPort(api.server.port(), "/healthz").statusCode()).isEqualTo(404);
        assertThat(api.getOnPort(api.server.managementPort(), "/accounts/1").statusCode()).isEqualTo(404);
        assertThat(api.get("/healthz").statusCode()).isEqualTo(200);
    }

    @Test
    void metricsStillAnswerWhenEveryApiThreadIsBlocked() throws Exception {
        List<Connection> held = new ArrayList<>();
        ExecutorService callers = Executors.newFixedThreadPool(24);
        try {
            for (int i = 0; i < 4; i++) {            // the whole pool: API requests now wait 2 s each
                held.add(api.db.connection());
            }
            List<CompletableFuture<Integer>> inFlight = new ArrayList<>();
            for (int i = 0; i < 24; i++) {           // more than TestServer's 8 API threads
                inFlight.add(CompletableFuture.supplyAsync(() -> {
                    try {
                        return api.get("/accounts/1").statusCode();
                    } catch (Exception e) {
                        return -1;
                    }
                }, callers));
            }
            Thread.sleep(300);

            long started = System.nanoTime();
            assertThat(api.get("/metrics").statusCode()).isEqualTo(200);
            assertThat(api.get("/readyz").statusCode()).isEqualTo(200);
            assertThat((System.nanoTime() - started) / 1_000_000).as("management answers at once").isLessThan(1_000);

            for (CompletableFuture<Integer> f : inFlight) {
                assertThat(f.get(30, TimeUnit.SECONDS)).isEqualTo(503);
            }
        } finally {
            for (Connection c : held) {
                c.close();
            }
            callers.shutdownNow();
        }
    }
}
