-- Years of history for the missing-index game day. Run with psql -v transfers=N.
-- Creates the 20 accounts the load test uses (ids 1-20 on a fresh database), then N completed
-- transfers of 1.00 in a ring (account i pays account i+1), so every account pays and receives
-- equally often and the balances still agree with the ledger.
\set ON_ERROR_STOP on

INSERT INTO accounts (owner, opening_balance, balance)
SELECT 'load-' || g, 1000000000, 1000000000 FROM generate_series(1, 20) g;

INSERT INTO transfers (from_account_id, to_account_id, amount, reference, idempotency_key, status, created_at)
SELECT 1 + (g % 20), 1 + ((g + 1) % 20), 1.00, 'history', 'history-' || g, 'COMPLETED',
       now() - interval '1 second' * g
FROM generate_series(1, :transfers) g;

INSERT INTO ledger_entries (transfer_id, account_id, amount, created_at)
SELECT id, from_account_id, -amount, created_at FROM transfers WHERE reference = 'history'
UNION ALL
SELECT id, to_account_id, amount, created_at FROM transfers WHERE reference = 'history';

VACUUM ANALYZE accounts, transfers, ledger_entries;

SELECT (SELECT count(*) FROM transfers) AS transfers, (SELECT count(*) FROM ledger_entries) AS ledger_entries;
