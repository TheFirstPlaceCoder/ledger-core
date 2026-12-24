\set ON_ERROR_STOP on
\pset pager off
BEGIN;

CREATE TEMP TABLE sample_history (
  sequence bigint PRIMARY KEY,
  account_id integer NOT NULL
);
CREATE INDEX sample_account_history ON sample_history(account_id, sequence DESC);
INSERT INTO sample_history SELECT i, i % 1250 FROM generate_series(1, 250000) AS i;
ANALYZE sample_history;

CREATE TEMP TABLE sample_holds (
  id bigint PRIMARY KEY,
  status varchar(8) NOT NULL,
  expires_at timestamptz NOT NULL
);
CREATE INDEX sample_active_holds_expiry ON sample_holds(expires_at, id) WHERE status = 'ACTIVE';
INSERT INTO sample_holds SELECT i,
  CASE WHEN i % 97 = 0 THEN 'ACTIVE' ELSE 'RELEASED' END,
  timestamptz '2026-01-01' + i * interval '1 second'
FROM generate_series(1, 150000) AS i;
ANALYZE sample_holds;

CREATE TEMP TABLE sample_outbox (
  event_id bigint PRIMARY KEY,
  next_attempt_at timestamptz NOT NULL,
  published_at timestamptz,
  failed_at timestamptz
);
CREATE INDEX sample_pending_outbox ON sample_outbox(next_attempt_at, event_id)
  WHERE published_at IS NULL AND failed_at IS NULL;
INSERT INTO sample_outbox SELECT i,
  timestamptz '2026-01-01' + i * interval '1 second',
  CASE WHEN i % 101 <> 0 THEN timestamptz '2026-01-04' END, NULL
FROM generate_series(1, 150000) AS i;
ANALYZE sample_outbox;

EXPLAIN (ANALYZE, BUFFERS)
SELECT * FROM sample_history WHERE account_id = 15 AND sequence < 175000 ORDER BY sequence DESC LIMIT 25;

EXPLAIN (ANALYZE, BUFFERS)
SELECT id FROM sample_holds WHERE status = 'ACTIVE' AND expires_at <= timestamptz '2026-01-01 01:00:00+00'
ORDER BY expires_at, id LIMIT 50;

EXPLAIN (ANALYZE, BUFFERS)
SELECT event_id FROM sample_outbox WHERE published_at IS NULL AND failed_at IS NULL
  AND next_attempt_at <= timestamptz '2026-01-01 01:00:00+00'
ORDER BY next_attempt_at, event_id LIMIT 8 FOR UPDATE SKIP LOCKED;

ROLLBACK;
