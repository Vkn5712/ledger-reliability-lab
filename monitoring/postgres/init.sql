-- Runs once, when the data volume is first created.
-- pg_stat_statements: per-query call counts and timings, the first stop when latency rises.
CREATE EXTENSION IF NOT EXISTS pg_stat_statements;
