package com.vknair.ledger;

import com.vknair.ledger.Models.Account;
import com.vknair.ledger.Models.AccountStatement;
import com.vknair.ledger.Models.CreateAccountRequest;
import com.vknair.ledger.Models.StatementEntry;
import com.vknair.ledger.Models.Transfer;
import com.vknair.ledger.Models.TransferRequest;
import com.vknair.ledger.Models.TransferResult;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Accounts and money transfers. Each transfer runs in one database transaction: it locks
 * both accounts, checks funds, moves the money and writes two ledger entries, or writes
 * nothing that changes a balance.
 */
public class LedgerService {

    private static final String UNIQUE_VIOLATION = "23505";

    private final Database db;

    public LedgerService(Database db) {
        this.db = db;
    }

    public Account createAccount(CreateAccountRequest req) throws SQLException {
        if (req == null || req.owner() == null || req.owner().isBlank()) {
            throw new ApiException(400, "owner is required");
        }
        BigDecimal opening = req.openingBalance() == null ? BigDecimal.ZERO : req.openingBalance();
        if (opening.signum() < 0 || opening.scale() > 2) {
            throw new ApiException(400, "openingBalance must be zero or more, with at most 2 decimals");
        }
        try (Connection c = db.connection();
             PreparedStatement ps = c.prepareStatement(
                     "INSERT INTO accounts (owner, opening_balance, balance) VALUES (?, ?, ?)", new String[]{"id"})) {
            ps.setString(1, req.owner().trim());
            ps.setBigDecimal(2, opening);
            ps.setBigDecimal(3, opening);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                keys.next();
                return findAccount(c, keys.getLong(1)).orElseThrow();
            }
        }
    }

    public Account getAccount(long id) throws SQLException {
        try (Connection c = db.connection()) {
            return findAccount(c, id).orElseThrow(() -> new ApiException(404, "account " + id + " not found"));
        }
    }

    /**
     * The newest ledger entries of one account. Fast only while the
     * {@code idx_ledger_entries_account_created} index exists: without it PostgreSQL reads the
     * whole table for every call (see the missing-index game day).
     */
    public AccountStatement statement(long accountId, int limit) throws SQLException {
        if (limit < 1 || limit > 200) {
            throw new ApiException(400, "limit must be between 1 and 200");
        }
        try (Connection c = db.connection()) {
            Account account = findAccount(c, accountId)
                    .orElseThrow(() -> new ApiException(404, "account " + accountId + " not found"));
            List<StatementEntry> entries = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT transfer_id, amount, created_at FROM ledger_entries WHERE account_id = ? "
                            + "ORDER BY created_at DESC, id DESC LIMIT ?")) {
                ps.setLong(1, accountId);
                ps.setInt(2, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        entries.add(new StatementEntry(rs.getLong(1), rs.getBigDecimal(2),
                                rs.getTimestamp(3).toLocalDateTime().toString()));
                    }
                }
            }
            return new AccountStatement(account.id(), account.balance(), entries);
        }
    }

    public TransferResult transfer(TransferRequest req, String idempotencyKey) throws SQLException {
        validate(req, idempotencyKey);

        try (Connection c = db.connection()) {
            c.setAutoCommit(false);
            c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            try {
                Optional<Transfer> earlier = findTransferByKey(c, idempotencyKey);
                if (earlier.isPresent()) {
                    c.rollback();
                    return new TransferResult(earlier.get(), true);
                }

                Map<Long, BigDecimal> balances = lockAccounts(c, req.fromAccountId(), req.toAccountId());
                for (long id : new long[]{req.fromAccountId(), req.toAccountId()}) {
                    if (!balances.containsKey(id)) {
                        throw new ApiException(404, "account " + id + " not found");
                    }
                }

                BigDecimal fromBalance = balances.get(req.fromAccountId());
                if (fromBalance.compareTo(req.amount()) < 0) {
                    long id = insertTransfer(c, req, idempotencyKey, "REJECTED", "INSUFFICIENT_FUNDS");
                    c.commit();
                    return new TransferResult(findTransfer(c, id), false);
                }

                updateBalance(c, req.fromAccountId(), fromBalance.subtract(req.amount()));
                updateBalance(c, req.toAccountId(), balances.get(req.toAccountId()).add(req.amount()));
                long id = insertTransfer(c, req, idempotencyKey, "COMPLETED", null);
                insertEntry(c, id, req.fromAccountId(), req.amount().negate());
                insertEntry(c, id, req.toAccountId(), req.amount());
                c.commit();
                return new TransferResult(findTransfer(c, id), false);
            } catch (SQLException e) {
                c.rollback();
                if (UNIQUE_VIOLATION.equals(e.getSQLState())) {
                    // Another request with the same key committed first: return that one.
                    Optional<Transfer> winner = findTransferByKey(c, idempotencyKey);
                    if (winner.isPresent()) {
                        return new TransferResult(winner.get(), true);
                    }
                }
                throw e;
            } catch (RuntimeException e) {
                c.rollback();
                throw e;
            }
        }
    }

    private static void validate(TransferRequest req, String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 64) {
            throw new ApiException(400, "Idempotency-Key header is required (1-64 characters)");
        }
        if (req == null || req.fromAccountId() == null || req.toAccountId() == null || req.amount() == null) {
            throw new ApiException(400, "fromAccountId, toAccountId and amount are required");
        }
        if (req.fromAccountId().equals(req.toAccountId())) {
            throw new ApiException(400, "cannot transfer to the same account");
        }
        if (req.amount().signum() <= 0 || req.amount().scale() > 2) {
            throw new ApiException(400, "amount must be positive, with at most 2 decimals");
        }
    }

    /** Locks both rows in id order, so two opposite transfers cannot deadlock. */
    private static Map<Long, BigDecimal> lockAccounts(Connection c, long a, long b) throws SQLException {
        Map<Long, BigDecimal> balances = new HashMap<>();
        for (long id : new long[]{Math.min(a, b), Math.max(a, b)}) {
            try (PreparedStatement ps = c.prepareStatement("SELECT balance FROM accounts WHERE id = ? FOR UPDATE")) {
                ps.setLong(1, id);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        balances.put(id, rs.getBigDecimal(1));
                    }
                }
            }
        }
        return balances;
    }

    private static void updateBalance(Connection c, long id, BigDecimal balance) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("UPDATE accounts SET balance = ? WHERE id = ?")) {
            ps.setBigDecimal(1, balance);
            ps.setLong(2, id);
            ps.executeUpdate();
        }
    }

    private static long insertTransfer(Connection c, TransferRequest req, String key, String status, String reason)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO transfers (from_account_id, to_account_id, amount, reference, idempotency_key, status, reason) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?)", new String[]{"id"})) {
            ps.setLong(1, req.fromAccountId());
            ps.setLong(2, req.toAccountId());
            ps.setBigDecimal(3, req.amount());
            ps.setString(4, req.reference());
            ps.setString(5, key);
            ps.setString(6, status);
            ps.setString(7, reason);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                keys.next();
                return keys.getLong(1);
            }
        }
    }

    private static void insertEntry(Connection c, long transferId, long accountId, BigDecimal amount) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO ledger_entries (transfer_id, account_id, amount) VALUES (?, ?, ?)")) {
            ps.setLong(1, transferId);
            ps.setLong(2, accountId);
            ps.setBigDecimal(3, amount);
            ps.executeUpdate();
        }
    }

    private static Optional<Account> findAccount(Connection c, long id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT id, owner, opening_balance, balance FROM accounts WHERE id = ?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(new Account(rs.getLong("id"), rs.getString("owner"),
                        rs.getBigDecimal("opening_balance"), rs.getBigDecimal("balance")));
            }
        }
    }

    private static Transfer findTransfer(Connection c, long id) throws SQLException {
        return queryTransfer(c, "SELECT * FROM transfers WHERE id = ?", ps -> ps.setLong(1, id)).orElseThrow();
    }

    private static Optional<Transfer> findTransferByKey(Connection c, String key) throws SQLException {
        return queryTransfer(c, "SELECT * FROM transfers WHERE idempotency_key = ?", ps -> ps.setString(1, key));
    }

    private interface Binder {
        void bind(PreparedStatement ps) throws SQLException;
    }

    private static Optional<Transfer> queryTransfer(Connection c, String sql, Binder binder) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            binder.bind(ps);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(new Transfer(rs.getLong("id"), rs.getLong("from_account_id"),
                        rs.getLong("to_account_id"), rs.getBigDecimal("amount"), rs.getString("reference"),
                        rs.getString("status"), rs.getString("reason")));
            }
        }
    }
}
