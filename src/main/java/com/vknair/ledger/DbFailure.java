package com.vknair.ledger;

import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;

/**
 * Sorts database errors into the few kinds an operator acts on differently. All of them except
 * {@link #OTHER} are about the database being unavailable or slow, not about the request, so the
 * API answers 503 with Retry-After and the client may try again.
 */
enum DbFailure {
    /** No connection: the pool timed out waiting, or the server is down or restarting. */
    UNAVAILABLE("database unavailable"),
    /** The statement ran past statement_timeout (SQLSTATE 57014). */
    TIMEOUT("database timeout"),
    /** A lock could not be taken (55P03). */
    LOCK("database lock not available"),
    /** Serialization failure or deadlock (40001, 40P01): safe to retry. */
    CONFLICT("database conflict, retry"),
    /** Anything else is a bug or bad data: 500. */
    OTHER("internal error");

    final String message;

    DbFailure(String message) {
        this.message = message;
    }

    boolean retryable() {
        return this != OTHER;
    }

    String metricLabel() {
        return name().toLowerCase();
    }

    static DbFailure classify(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof SQLTransientConnectionException) {
                return UNAVAILABLE;
            }
            if (t instanceof SQLException sql) {
                for (SQLException e = sql; e != null; e = e.getNextException()) {
                    DbFailure kind = ofState(e.getSQLState());
                    if (kind != OTHER) {
                        return kind;
                    }
                }
            }
        }
        return OTHER;
    }

    static DbFailure ofState(String state) {
        if (state == null) {
            return OTHER;
        }
        // Class 08: connection exception. 57P01-57P03: server shutting down or not accepting connections.
        if (state.startsWith("08") || state.equals("57P01") || state.equals("57P02") || state.equals("57P03")) {
            return UNAVAILABLE;
        }
        return switch (state) {
            case "57014" -> TIMEOUT;
            case "55P03" -> LOCK;
            case "40001", "40P01" -> CONFLICT;
            default -> OTHER;
        };
    }
}
