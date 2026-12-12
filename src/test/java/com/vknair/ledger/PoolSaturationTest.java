package com.vknair.ledger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.http.HttpResponse;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Every pooled connection is busy (as when queries queue behind a lock). Requests should fail
 * fast with 503, but the replica must stay ready: its database is reachable, just busy, and
 * failing readiness on every replica at once would turn a slowdown into a full outage.
 */
class PoolSaturationTest {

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
    void fullPoolGives503ButStaysReady() throws Exception {
        List<Connection> held = new ArrayList<>();
        try {
            for (int i = 0; i < 4; i++) {          // TestServer's pool size
                held.add(api.db.connection());
            }
            Thread.sleep(2_500);                   // let the background readiness check run again

            HttpResponse<String> request = api.get("/accounts/1");
            assertThat(request.statusCode()).isEqualTo(503);
            assertThat(request.body()).contains("database unavailable");

            assertThat(api.get("/readyz").statusCode()).isEqualTo(200);
            assertThat(api.get("/metrics").body()).contains("ledger_db_pool_connections{state=\"active\"} 4");
        } finally {
            for (Connection c : held) {
                c.close();
            }
        }
        assertThat(api.get("/accounts/999").statusCode()).isEqualTo(404);
    }
}
