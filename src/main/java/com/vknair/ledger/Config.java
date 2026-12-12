package com.vknair.ledger;

import java.util.Map;

/** Runtime settings, read from environment variables so the same image runs anywhere. */
public record Config(
        String bindAddress,
        int port,
        int managementPort,
        String dbUrl,
        String dbUser,
        String dbPassword,
        int dbPoolSize,
        long dbConnectTimeoutMs,
        long dbStatementTimeoutMs,
        int httpThreads,
        int shutdownGraceSeconds,
        String version) {

    /** In-memory H2 that behaves like PostgreSQL, for running without a database server. */
    public static final String H2_URL =
            "jdbc:h2:mem:ledger;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1";

    public static Config fromEnv() {
        return from(System.getenv());
    }

    static Config from(Map<String, String> env) {
        String version = LedgerServer.class.getPackage().getImplementationVersion();
        return new Config(
                env.getOrDefault("BIND_ADDRESS", "0.0.0.0"),
                intOf(env, "PORT", 8080),
                intOf(env, "MANAGEMENT_PORT", 8081),
                env.getOrDefault("DB_URL", H2_URL),
                env.get("DB_USER"),
                env.get("DB_PASSWORD"),
                intOf(env, "DB_POOL_SIZE", 10),
                intOf(env, "DB_CONNECT_TIMEOUT_MS", 2000),
                intOf(env, "DB_STATEMENT_TIMEOUT_MS", 3000),
                intOf(env, "HTTP_THREADS", 32),
                intOf(env, "SHUTDOWN_GRACE_SECONDS", 10),
                env.getOrDefault("APP_VERSION", version == null ? "dev" : version));
    }

    private static int intOf(Map<String, String> env, String name, int fallback) {
        String value = env.get(name);
        return value == null || value.isBlank() ? fallback : Integer.parseInt(value.trim());
    }
}
