package com.vknair.ledger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;

/** The service pointed at a PostgreSQL port where nothing listens. */
class DatabaseDownTest {

    private static TestServer api;

    @BeforeAll
    static void start() throws Exception {
        api = TestServer.start("jdbc:postgresql://127.0.0.1:1/ledger", 500);
    }

    @AfterAll
    static void stop() {
        api.close();
    }

    @Test
    void stillAliveSoTheOrchestratorDoesNotRestartIt() throws Exception {
        assertThat(api.get("/healthz").statusCode()).isEqualTo(200);
    }

    @Test
    void notReadySoTrafficIsSentElsewhere() throws Exception {
        HttpResponse<String> res = api.get("/readyz");
        assertThat(res.statusCode()).isEqualTo(503);
        assertThat(res.body()).contains("schema not ready");
    }

    @Test
    void apiFailsFastWith503AndRetryAfter() throws Exception {
        long started = System.nanoTime();
        HttpResponse<String> res = api.post("/accounts", "{\"owner\":\"x\",\"openingBalance\":1}");
        long tookMs = (System.nanoTime() - started) / 1_000_000;

        assertThat(res.statusCode()).isEqualTo(503);
        assertThat(res.headers().firstValue("Retry-After")).contains("1");
        assertThat(res.body()).contains("database unavailable");
        assertThat(tookMs).as("should give up after the 500 ms pool timeout, not hang").isLessThan(3_000);
    }

    @Test
    void metricsShowTheOutage() throws Exception {
        api.get("/accounts/1");
        String metrics = api.get("/metrics").body();
        assertThat(metrics)
                .contains("ledger_ready 0")
                .containsPattern("ledger_db_errors_total\\{kind=\"unavailable\"} [1-9]")
                .containsPattern("http_server_request_duration_seconds_count\\{[^}]*status=\"503\"[^}]*} [1-9]");
    }
}
