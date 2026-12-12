package com.vknair.ledger;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.vknair.ledger.Models.CreateAccountRequest;
import com.vknair.ledger.Models.TransferRequest;
import com.vknair.ledger.Models.TransferResult;
import io.prometheus.metrics.exporter.httpserver.MetricsHandler;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Payments ledger REST API on the JDK's HTTP server.
 *
 * <pre>
 * POST /accounts                     {"owner": "...", "openingBalance": 1000.00}  -> 201
 * GET  /accounts/{id}                                                           -> 200 | 404
 * GET  /accounts/{id}/statement?limit=50   newest ledger entries first          -> 200 | 404
 * POST /transfers   {"fromAccountId", "toAccountId", "amount", "reference"}
 *                   header Idempotency-Key                                     -> 201 | 422 | 400 | 404
 *                   (a repeated key returns the original transfer)             -> 200
 *
 * Management port (MANAGEMENT_PORT, default 8081), with its own threads:
 * GET  /healthz     liveness: the process can answer; never checks the database
 * GET  /readyz      readiness: schema in place and database reachable          -> 200 | 503
 * GET  /metrics     Prometheus metrics
 * </pre>
 *
 * Why a second port: when every API thread is stuck waiting on the database, health checks and
 * /metrics on the same thread pool time out too, and monitoring goes blind exactly when it is
 * needed. The lock-contention game day found this; see postmortems/.
 *
 * When the database is down or slow the API answers 503 with Retry-After within about
 * {@code DB_CONNECT_TIMEOUT_MS}, instead of hanging.
 */
public final class LedgerServer {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern ACCOUNT = Pattern.compile("/accounts/(\\d{1,18})");
    private static final Pattern STATEMENT = Pattern.compile("/accounts/(\\d{1,18})/statement");

    private final HttpServer http;
    private final HttpServer management;
    private final ExecutorService workers;
    private final ExecutorService managementWorkers;
    private final ScheduledExecutorService background;
    private final Database db;
    private final LedgerService service;
    private final Metrics metrics;
    private final int shutdownGraceSeconds;

    private volatile boolean schemaReady;
    private volatile boolean databaseUp;
    private volatile boolean shuttingDown;

    private LedgerServer(Config config, Database db) throws IOException {
        this.db = db;
        this.service = new LedgerService(db);
        this.shutdownGraceSeconds = config.shutdownGraceSeconds();
        this.metrics = new Metrics(db, this::ready, config.version());
        this.http = HttpServer.create(new InetSocketAddress(config.bindAddress(), config.port()), 128);
        this.workers = Executors.newFixedThreadPool(config.httpThreads(), Thread.ofPlatform().name("http-", 0).factory());
        this.background = Executors.newScheduledThreadPool(1, Thread.ofPlatform().name("background").daemon().factory());

        http.createContext("/", this::dispatch);
        http.setExecutor(workers);

        this.management = HttpServer.create(new InetSocketAddress(config.bindAddress(), config.managementPort()), 16);
        this.managementWorkers = Executors.newFixedThreadPool(4, Thread.ofPlatform().name("management-", 0).factory());
        management.createContext("/metrics", new MetricsHandler(metrics.registry));
        management.createContext("/healthz", this::dispatch);
        management.createContext("/readyz", this::dispatch);
        management.setExecutor(managementWorkers);
    }

    /** Starts listening at once; the schema is created in the background as soon as the database answers. */
    public static LedgerServer start(Config config, Database db) throws IOException {
        LedgerServer server = new LedgerServer(config, db);
        server.http.start();
        server.management.start();
        server.background.execute(server::migrateUntilDone);
        server.background.scheduleWithFixedDelay(server::checkDatabase, 0, 2, TimeUnit.SECONDS);
        JsonLog.info("started", "port", server.port(), "management_port", server.managementPort(), "version", config.version(),
                "database", config.dbUrl().split("[;?]")[0]);
        return server;
    }

    public int port() {
        return http.getAddress().getPort();
    }

    public int managementPort() {
        return management.getAddress().getPort();
    }

    public boolean ready() {
        return schemaReady && databaseUp && !shuttingDown;
    }

    /**
     * Graceful stop: report not ready, stop accepting connections, let requests in flight finish
     * (up to SHUTDOWN_GRACE_SECONDS), then close the pool.
     */
    public void stop() {
        if (shuttingDown) {
            return;
        }
        shuttingDown = true;
        long started = System.nanoTime();
        JsonLog.info("shutdown_started", "grace_seconds", shutdownGraceSeconds);
        http.stop(shutdownGraceSeconds);
        workers.shutdown();
        try {
            workers.awaitTermination(shutdownGraceSeconds, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        background.shutdownNow();
        db.close();
        management.stop(0);
        managementWorkers.shutdownNow();
        JsonLog.info("shutdown_complete", "duration_ms", (System.nanoTime() - started) / 1_000_000);
    }

    private void migrateUntilDone() {
        long delayMs = 250;
        for (int attempt = 1; !shuttingDown; attempt++) {
            try {
                db.migrate();
                schemaReady = true;
                JsonLog.info("schema_ready", "attempt", attempt);
                return;
            } catch (Exception e) {
                JsonLog.warn("schema_migration_failed", "attempt", attempt, "error", e.getMessage(),
                        "retry_in_ms", delayMs);
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException ie) {
                    return;
                }
                delayMs = Math.min(delayMs * 2, 5_000);
            }
        }
    }

    /** Runs every 2 s, so /readyz answers from memory and probes never queue up on the database. */
    private void checkDatabase() {
        boolean up = db.ping();
        if (up != databaseUp) {
            if (up) {
                JsonLog.info("database_reachable");
            } else {
                JsonLog.error("database_unreachable");
            }
        }
        databaseUp = up;
    }

    private record Reply(int status, Object body) {
    }

    private void dispatch(HttpExchange ex) throws IOException {
        long started = System.nanoTime();
        String method = ex.getRequestMethod();
        String path = ex.getRequestURI().getPath();
        String requestId = ex.getRequestHeaders().getFirst("X-Request-Id");
        if (requestId == null || requestId.isBlank() || requestId.length() > 64) {
            requestId = UUID.randomUUID().toString();
        }

        boolean onManagementPort = ex.getLocalAddress().getPort() == managementPort();
        String route = route(method, path);
        if (onManagementPort != (route.equals("/healthz") || route.equals("/readyz"))) {
            route = "unmatched";
        }
        Reply reply;
        DbFailure failure = null;
        try {
            reply = handle(route, ex);
        } catch (ApiException e) {
            reply = new Reply(e.status(), Map.of("error", e.getMessage()));
        } catch (SQLException e) {
            failure = DbFailure.classify(e);
            reply = new Reply(failure.retryable() ? 503 : 500, Map.of("error", failure.message));
            if (failure == DbFailure.OTHER) {
                JsonLog.error("unexpected_sql_error", "request_id", requestId, "sql_state", e.getSQLState(),
                        "error", e.getMessage());
            }
        } catch (Exception e) {
            failure = DbFailure.classify(e);
            if (failure == DbFailure.OTHER) {
                reply = new Reply(500, Map.of("error", "internal error"));
                JsonLog.error("unhandled_error", "request_id", requestId, "error", String.valueOf(e));
            } else {
                reply = new Reply(503, Map.of("error", failure.message));
            }
        }

        byte[] bytes = JSON.writeValueAsBytes(reply.body());
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.getResponseHeaders().set("X-Request-Id", requestId);
        if (reply.status() == 503) {
            ex.getResponseHeaders().set("Retry-After", "1");
        }
        ex.sendResponseHeaders(reply.status(), bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }

        double seconds = (System.nanoTime() - started) / 1e9;
        boolean probe = route.equals("/healthz") || route.equals("/readyz");
        if (failure != null) {
            metrics.dbErrors.labelValues(failure.metricLabel()).inc();
        }
        if (!probe) {
            metrics.requests.labelValues(methodLabel(method), route, String.valueOf(reply.status())).observe(seconds);
        }
        if (!probe || reply.status() >= 500) {
            JsonLog.info("http_request", "request_id", requestId, "method", method, "route", route,
                    "status", reply.status(), "duration_ms", Math.round(seconds * 1000),
                    "error", reply.status() >= 500 ? ((Map<?, ?>) reply.body()).get("error") : null);
        }
    }

    /** The route template, so metric labels stay few no matter which ids are requested. */
    static String route(String method, String path) {
        if (path.equals("/healthz") || path.equals("/readyz") || path.equals("/accounts") || path.equals("/transfers")) {
            return path;
        }
        if (ACCOUNT.matcher(path).matches()) {
            return "/accounts/{id}";
        }
        if (STATEMENT.matcher(path).matches()) {
            return "/accounts/{id}/statement";
        }
        return "unmatched";
    }

    private static String methodLabel(String method) {
        return switch (method) {
            case "GET", "POST", "PUT", "DELETE", "HEAD", "OPTIONS", "PATCH" -> method;
            default -> "other";
        };
    }

    private Reply handle(String route, HttpExchange ex) throws Exception {
        String method = ex.getRequestMethod();
        String path = ex.getRequestURI().getPath();
        switch (route) {
            case "/healthz":
                return new Reply(200, Map.of("status", "alive"));
            case "/readyz":
                if (ready()) {
                    return new Reply(200, Map.of("status", "ready"));
                }
                String why = shuttingDown ? "shutting down" : !schemaReady ? "schema not ready" : "database unavailable";
                return new Reply(503, Map.of("status", "not ready", "reason", why));
            case "/accounts":
                requireMethod(method, "POST", path);
                return new Reply(201, service.createAccount(read(ex, CreateAccountRequest.class)));
            case "/accounts/{id}": {
                requireMethod(method, "GET", path);
                Matcher m = ACCOUNT.matcher(path);
                m.matches();
                return new Reply(200, service.getAccount(Long.parseLong(m.group(1))));
            }
            case "/accounts/{id}/statement": {
                requireMethod(method, "GET", path);
                Matcher m = STATEMENT.matcher(path);
                m.matches();
                return new Reply(200, service.statement(Long.parseLong(m.group(1)), limit(ex)));
            }
            case "/transfers": {
                requireMethod(method, "POST", path);
                TransferResult result = service.transfer(read(ex, TransferRequest.class),
                        ex.getRequestHeaders().getFirst("Idempotency-Key"));
                int status;
                String outcome;
                if (result.replayed()) {
                    status = 200;
                    outcome = "replayed";
                } else if ("COMPLETED".equals(result.transfer().status())) {
                    status = 201;
                    outcome = "completed";
                } else {
                    status = 422;
                    outcome = "rejected";
                }
                metrics.transfers.labelValues(outcome).inc();
                return new Reply(status, result.transfer());
            }
            default:
                throw new ApiException(404, "no route for " + method + " " + path);
        }
    }

    private static void requireMethod(String actual, String expected, String path) {
        if (!expected.equals(actual)) {
            throw new ApiException(405, actual + " not allowed on " + path);
        }
    }

    private static int limit(HttpExchange ex) {
        String query = ex.getRequestURI().getRawQuery();
        if (query == null) {
            return 50;
        }
        for (String pair : query.split("&")) {
            String[] kv = pair.split("=", 2);
            if (kv.length == 2 && kv[0].equals("limit")) {
                try {
                    return Integer.parseInt(URLDecoder.decode(kv[1], StandardCharsets.UTF_8));
                } catch (NumberFormatException e) {
                    throw new ApiException(400, "limit must be a number");
                }
            }
        }
        return 50;
    }

    private static <T> T read(HttpExchange ex, Class<T> type) throws IOException {
        byte[] body = ex.getRequestBody().readAllBytes();
        if (body.length == 0) {
            throw new ApiException(400, "request body is required");
        }
        try {
            return JSON.readValue(body, type);
        } catch (MismatchedInputException e) {
            throw new ApiException(400, "invalid request body");
        } catch (IOException e) {
            throw new ApiException(400, "malformed JSON");
        }
    }

    public static void main(String[] args) throws IOException {
        Config config = Config.fromEnv();
        Database db = new Database(config);
        LedgerServer server = start(config, db);
        // SIGTERM (docker stop, Kubernetes) runs this: finish in-flight requests, then exit.
        Runtime.getRuntime().addShutdownHook(new Thread(server::stop, "shutdown"));
    }
}
