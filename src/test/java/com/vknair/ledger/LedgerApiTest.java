package com.vknair.ledger;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.http.HttpResponse;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class LedgerApiTest {

    private static final ObjectMapper JSON = new ObjectMapper();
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
    void livenessAndReadinessAnswer200WhenHealthy() throws Exception {
        assertThat(api.get("/healthz").statusCode()).isEqualTo(200);
        HttpResponse<String> ready = api.get("/readyz");
        assertThat(ready.statusCode()).isEqualTo(200);
        assertThat(ready.body()).contains("\"ready\"");
    }

    @Test
    void statementListsNewestEntriesFirst() throws Exception {
        long alice = account("alice", "100.00");
        long bob = account("bob", "0.00");
        assertThat(transfer(alice, bob, "10.00").statusCode()).isEqualTo(201);
        assertThat(transfer(alice, bob, "2.50").statusCode()).isEqualTo(201);

        HttpResponse<String> res = api.get("/accounts/" + alice + "/statement?limit=10");
        assertThat(res.statusCode()).isEqualTo(200);
        JsonNode body = JSON.readTree(res.body());
        assertThat(body.get("balance").decimalValue()).isEqualByComparingTo("87.50");
        assertThat(body.get("entries")).hasSize(2);
        assertThat(body.get("entries").get(0).get("amount").decimalValue()).isEqualByComparingTo("-2.50");
        assertThat(body.get("entries").get(1).get("amount").decimalValue()).isEqualByComparingTo("-10.00");
    }

    @Test
    void statementRejectsBadLimitsAndUnknownAccounts() throws Exception {
        long carol = account("carol", "5.00");
        assertThat(api.get("/accounts/" + carol + "/statement?limit=0").statusCode()).isEqualTo(400);
        assertThat(api.get("/accounts/" + carol + "/statement?limit=abc").statusCode()).isEqualTo(400);
        assertThat(api.get("/accounts/999999/statement").statusCode()).isEqualTo(404);
    }

    @Test
    void wrongMethodIs405AndUnknownPathIs404() throws Exception {
        assertThat(api.get("/transfers").statusCode()).isEqualTo(405);
        assertThat(api.get("/accounts/1/nothing-here").statusCode()).isEqualTo(404);
    }

    @Test
    void echoesTheCallersRequestId() throws Exception {
        HttpResponse<String> res = api.post("/accounts", "{\"owner\":\"dave\",\"openingBalance\":1}",
                "X-Request-Id", "trace-abc-123");
        assertThat(res.headers().firstValue("X-Request-Id")).contains("trace-abc-123");
    }

    @Test
    void metricsCountRequestsByRouteTemplateAndTransfersByOutcome() throws Exception {
        long erin = account("erin", "1.00");
        long frank = account("frank", "0.00");
        String key = UUID.randomUUID().toString();
        api.post("/transfers", transferJson(erin, frank, "1.00"), "Idempotency-Key", key);
        api.post("/transfers", transferJson(erin, frank, "1.00"), "Idempotency-Key", key);
        transfer(erin, frank, "50.00");
        api.get("/accounts/" + erin);
        api.get("/no/such/path");

        String metrics = api.get("/metrics").body();
        assertThat(metrics)
                .contains("route=\"/accounts/{id}\"")
                .contains("route=\"unmatched\"")
                .doesNotContain("route=\"/accounts/" + erin + "\"")
                .doesNotContain("route=\"/readyz\"")
                .containsPattern("http_server_request_duration_seconds_bucket\\{[^}]*le=\"0\\.5\"[^}]*}")
                .containsPattern("ledger_transfers_total\\{outcome=\"completed\"} [1-9]")
                .containsPattern("ledger_transfers_total\\{outcome=\"replayed\"} [1-9]")
                .containsPattern("ledger_transfers_total\\{outcome=\"rejected\"} [1-9]")
                .contains("ledger_ready 1")
                .contains("ledger_db_pool_connections{state=\"max\"} 4")
                .contains("ledger_build_info{version=\"test\"} 1")
                .contains("jvm_memory_used_bytes");
    }

    private long account(String owner, String opening) throws Exception {
        HttpResponse<String> res = api.post("/accounts",
                "{\"owner\":\"" + owner + "\",\"openingBalance\":" + opening + "}");
        assertThat(res.statusCode()).isEqualTo(201);
        return JSON.readTree(res.body()).get("id").asLong();
    }

    private HttpResponse<String> transfer(long from, long to, String amount) throws Exception {
        return api.post("/transfers", transferJson(from, to, amount), "Idempotency-Key", UUID.randomUUID().toString());
    }

    private static String transferJson(long from, long to, String amount) {
        return "{\"fromAccountId\":" + from + ",\"toAccountId\":" + to + ",\"amount\":" + amount + "}";
    }
}
