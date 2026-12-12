package com.vknair.ledger;

import java.math.BigDecimal;
import java.util.List;

/** Request and response bodies of the ledger API. */
public final class Models {

    private Models() {
    }

    public record CreateAccountRequest(String owner, BigDecimal openingBalance) {
    }

    public record TransferRequest(Long fromAccountId, Long toAccountId, BigDecimal amount, String reference) {
    }

    public record Account(long id, String owner, BigDecimal openingBalance, BigDecimal balance) {
    }

    public record Transfer(long id, long fromAccountId, long toAccountId, BigDecimal amount,
                           String reference, String status, String reason) {
    }

    public record StatementEntry(long transferId, BigDecimal amount, String createdAt) {
    }

    public record AccountStatement(long accountId, BigDecimal balance, List<StatementEntry> entries) {
    }

    /** A transfer plus whether this request created it or replayed an earlier one. */
    public record TransferResult(Transfer transfer, boolean replayed) {
    }
}
