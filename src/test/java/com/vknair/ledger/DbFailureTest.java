package com.vknair.ledger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;

import static org.assertj.core.api.Assertions.assertThat;

class DbFailureTest {

    @ParameterizedTest
    @CsvSource({
            "08001, UNAVAILABLE",   // could not connect
            "08006, UNAVAILABLE",   // connection lost mid-query
            "57P01, UNAVAILABLE",   // server shutting down (admin_shutdown)
            "57014, TIMEOUT",       // statement_timeout
            "55P03, LOCK",          // lock_not_available
            "40001, CONFLICT",      // serialization_failure
            "40P01, CONFLICT",      // deadlock_detected
            "23505, OTHER",         // unique violation is handled by the service, never a 503
            "42P01, OTHER"          // undefined table is a bug
    })
    void mapsSqlStates(String state, DbFailure expected) {
        assertThat(DbFailure.classify(new SQLException("boom", state))).isEqualTo(expected);
    }

    @Test
    void poolTimeoutIsUnavailable() {
        assertThat(DbFailure.classify(new SQLTransientConnectionException("pool timed out")))
                .isEqualTo(DbFailure.UNAVAILABLE);
    }

    @Test
    void looksThroughWrappedCauses() {
        RuntimeException wrapped = new RuntimeException(new SQLException("cancelled", "57014"));
        assertThat(DbFailure.classify(wrapped)).isEqualTo(DbFailure.TIMEOUT);
    }

    @Test
    void routeTemplatesKeepLabelsBounded() {
        assertThat(LedgerServer.route("GET", "/accounts/42")).isEqualTo("/accounts/{id}");
        assertThat(LedgerServer.route("GET", "/accounts/42/statement")).isEqualTo("/accounts/{id}/statement");
        assertThat(LedgerServer.route("GET", "/accounts/abc")).isEqualTo("unmatched");
        assertThat(LedgerServer.route("GET", "/wp-admin")).isEqualTo("unmatched");
    }
}
