package com.vknair.ledger;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;

/** Starts the API on a free port for one test class and sends it requests. */
final class TestServer implements AutoCloseable {

    final LedgerServer server;
    final Database db;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private TestServer(LedgerServer server, Database db) {
        this.server = server;
        this.db = db;
    }

    static TestServer withH2() throws Exception {
        String url = "jdbc:h2:mem:t" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1";
        return start(url, 2000);
    }

    static TestServer start(String dbUrl, long connectTimeoutMs) throws Exception {
        Config config = new Config("127.0.0.1", 0, 0, dbUrl, "ledger", "ledger", 4, connectTimeoutMs, 3000, 8, 1, "test");
        Database db = new Database(config);
        return new TestServer(LedgerServer.start(config, db), db);
    }

    void awaitReady() throws Exception {
        long deadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < deadline) {
            if (get("/readyz").statusCode() == 200) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("server never became ready");
    }

    HttpResponse<String> get(String path) throws Exception {
        return send(HttpRequest.newBuilder(uri(path)).GET());
    }

    HttpResponse<String> post(String path, String json, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri(path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json));
        if (headers.length > 0) {
            b.headers(headers);
        }
        return send(b);
    }

    private HttpResponse<String> send(HttpRequest.Builder b) throws Exception {
        return client.send(b.timeout(Duration.ofSeconds(10)).build(), HttpResponse.BodyHandlers.ofString());
    }

    /** Health checks and metrics live on the management port, everything else on the API port. */
    private URI uri(String path) {
        boolean management = path.equals("/healthz") || path.equals("/readyz") || path.equals("/metrics");
        return URI.create("http://127.0.0.1:" + (management ? server.managementPort() : server.port()) + path);
    }

    /** For tests that need a path on the other port. */
    HttpResponse<String> getOnPort(int port, String path) throws Exception {
        return send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET());
    }

    @Override
    public void close() {
        server.stop();
    }
}
