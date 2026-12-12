# PostgresLongRunningTransaction

**Meaning:** a transaction on the `ledger` database has been open for over a minute. Open
transactions keep their locks; if they lock `accounts`, every transfer and balance read queues
behind them until `statement_timeout` (3 s) cancels it with `503 database timeout`.

## 1. Who is blocking whom?

```bash
docker compose exec -T postgres psql -U ledger -d ledger -c "
  SELECT blocker.pid, blocker.application_name, blocker.usename, blocker.state,
         date_trunc('second', now() - blocker.xact_start) AS transaction_age,
         count(waiter.pid) AS queries_waiting, left(blocker.query, 80) AS query
  FROM pg_stat_activity waiter
  JOIN pg_stat_activity blocker ON blocker.pid = ANY (pg_blocking_pids(waiter.pid))
  GROUP BY 1, 2, 3, 4, 5, 7;"
```

No rows: the transaction is old but blocks nobody (often `idle in transaction`, a client that
forgot to commit). Ticket it to the owner; no need to terminate.

## 2. Decide

- A migration or a manual session (`application_name` tells you): ask the owner, then terminate.
- The API's own connection (`ledger-api`): should not happen with a 3 s statement timeout. Capture
  the query, then terminate.

## 3. Terminate

`pg_terminate_backend` ends the session and rolls back its transaction. Nothing it did is kept.

```bash
docker compose exec -T postgres psql -U ledger -d ledger -c "SELECT pg_terminate_backend(<pid>);"
```

Waiting queries get their locks within a second and the API recovers by itself.

## 4. Prevent

Migrations that lock busy tables should set `lock_timeout` (for example `SET lock_timeout = '2s'`)
so they give up instead of blocking traffic, and do slow work outside the locking transaction.
