package com.vknair.ledger;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;

/**
 * A bounded JDBC connection pool plus schema setup. Works with PostgreSQL or with H2.
 *
 * <p>Reliability settings:
 * <ul>
 *   <li>Waiting for a connection gives up after {@code connectTimeoutMs}, so a database outage
 *       turns into fast 503s instead of requests piling up.</li>
 *   <li>On PostgreSQL every connection gets a {@code statement_timeout}, so a query stuck behind
 *       a lock is cancelled instead of holding a connection forever.</li>
 *   <li>The pool starts even when the database is down and connects once it is back.</li>
 * </ul>
 */
public final class Database implements AutoCloseable {

    /** Any fixed number works; replicas only need to agree on it. */
    private static final long MIGRATION_LOCK_ID = 727_100L;

    private final HikariDataSource pool;
    private final boolean postgres;
    private final long statementTimeoutMs;
    private final String url;
    private final Properties pingProperties = new Properties();

    public Database(Config config) {
        this(config.dbUrl(), config.dbUser(), config.dbPassword(), config.dbPoolSize(),
                config.dbConnectTimeoutMs(), config.dbStatementTimeoutMs());
    }

    public Database(String url, String user, String password, int poolSize,
                    long connectTimeoutMs, long statementTimeoutMs) {
        this.postgres = url.startsWith("jdbc:postgresql:");
        this.statementTimeoutMs = statementTimeoutMs;
        this.url = url;
        if (user != null) {
            pingProperties.setProperty("user", user);
        }
        if (password != null) {
            pingProperties.setProperty("password", password);
        }
        if (postgres) {
            pingProperties.setProperty("connectTimeout", "1");
            pingProperties.setProperty("socketTimeout", "2");
            pingProperties.setProperty("ApplicationName", "ledger-readiness");
        }

        HikariConfig hc = new HikariConfig();
        hc.setPoolName("ledger-db");
        hc.setJdbcUrl(url);
        hc.setUsername(user);
        hc.setPassword(password);
        hc.setMaximumPoolSize(poolSize);
        hc.setConnectionTimeout(connectTimeoutMs);
        hc.setValidationTimeout(Math.max(250, Math.min(1000, connectTimeoutMs - 1)));
        // Start even when the database is unreachable; readiness reports it until it is back.
        hc.setInitializationFailTimeout(-1);
        if (postgres) {
            hc.setConnectionInitSql("SET statement_timeout = " + statementTimeoutMs);
            hc.addDataSourceProperty("connectTimeout", Math.max(1, connectTimeoutMs / 1000));
            hc.addDataSourceProperty("socketTimeout", 30);
            hc.addDataSourceProperty("tcpKeepAlive", true);
            hc.addDataSourceProperty("ApplicationName", "ledger-api");
        }
        this.pool = new HikariDataSource(hc);
    }

    public Connection connection() throws SQLException {
        return pool.getConnection();
    }

    public boolean isPostgres() {
        return postgres;
    }

    /**
     * True when the database accepts a new connection and answers within a second.
     *
     * <p>Deliberately bypasses the pool. If readiness borrowed from the pool, a burst of slow
     * queries that fills it would mark every replica not ready at once, and the load balancer
     * would turn a slowdown into a full outage. Readiness answers "can this replica reach its
     * database?", not "is the pool busy?"; pool saturation has its own metric and alert.
     */
    public boolean ping() {
        try (Connection c = DriverManager.getConnection(url, pingProperties)) {
            return c.isValid(1);
        } catch (SQLException e) {
            return false;
        }
    }

    /**
     * Creates the tables and indexes if they are missing. On PostgreSQL it holds an advisory
     * lock while doing so, so replicas that start together do not race on the same DDL, and it
     * lifts the statement timeout, because rebuilding an index on a big table takes a while.
     */
    public void migrate() throws SQLException {
        String ddl;
        try (InputStream in = Database.class.getClassLoader().getResourceAsStream("ledger-schema.sql")) {
            if (in == null) {
                throw new IllegalStateException("ledger-schema.sql not found");
            }
            ddl = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        try (Connection c = pool.getConnection(); Statement s = c.createStatement()) {
            if (postgres) {
                s.execute("SET statement_timeout = 0");
                s.execute("SELECT pg_advisory_lock(" + MIGRATION_LOCK_ID + ")");
            }
            try {
                for (String sql : ddl.replaceAll("(?m)^--.*$", "").split(";")) {
                    if (!sql.isBlank()) {
                        s.execute(sql);
                    }
                }
            } finally {
                if (postgres) {
                    s.execute("SELECT pg_advisory_unlock(" + MIGRATION_LOCK_ID + ")");
                    s.execute("SET statement_timeout = " + statementTimeoutMs);
                }
            }
        }
    }

    /** Pool numbers for the metrics endpoint: active, idle, waiting threads, maximum size. */
    public int[] poolStats() {
        HikariPoolMXBean bean = pool.getHikariPoolMXBean();
        if (bean == null) {
            return new int[]{0, 0, 0, pool.getMaximumPoolSize()};
        }
        return new int[]{bean.getActiveConnections(), bean.getIdleConnections(),
                bean.getThreadsAwaitingConnection(), pool.getMaximumPoolSize()};
    }

    @Override
    public void close() {
        pool.close();
    }
}
