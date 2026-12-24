CREATE TABLE currencies (
  code varchar(3) PRIMARY KEY,
  minor_scale smallint NOT NULL CHECK (minor_scale BETWEEN 0 AND 3)
);
INSERT INTO currencies VALUES ('USD', 2), ('EUR', 2), ('JPY', 0), ('KWD', 3);

CREATE TABLE accounts (
  id uuid PRIMARY KEY,
  currency varchar(3) NOT NULL REFERENCES currencies(code),
  type varchar(8) NOT NULL CHECK (type IN ('WALLET', 'CLEARING')),
  status varchar(8) NOT NULL CHECK (status IN ('ACTIVE', 'FROZEN')),
  posted_minor bigint NOT NULL DEFAULT 0 CHECK (posted_minor BETWEEN -9000000000000000 AND 9000000000000000),
  held_minor bigint NOT NULL DEFAULT 0 CHECK (held_minor BETWEEN 0 AND 9000000000000000),
  UNIQUE (id, currency),
  CHECK ((type = 'WALLET' AND posted_minor >= held_minor) OR (type = 'CLEARING' AND held_minor = 0))
);
CREATE UNIQUE INDEX one_clearing_per_currency ON accounts(currency) WHERE type = 'CLEARING';
INSERT INTO accounts(id, currency, type, status) VALUES
  ('00000000-0000-0000-0000-000000000001', 'USD', 'CLEARING', 'ACTIVE'),
  ('00000000-0000-0000-0000-000000000002', 'EUR', 'CLEARING', 'ACTIVE'),
  ('00000000-0000-0000-0000-000000000003', 'JPY', 'CLEARING', 'ACTIVE'),
  ('00000000-0000-0000-0000-000000000004', 'KWD', 'CLEARING', 'ACTIVE');

CREATE TABLE journals (
  id uuid PRIMARY KEY,
  type varchar(8) NOT NULL CHECK (type IN ('FUNDING', 'TRANSFER', 'CAPTURE', 'REVERSAL')),
  occurred_at timestamptz NOT NULL,
  request_id uuid NOT NULL,
  reverses uuid UNIQUE REFERENCES journals(id),
  sealed boolean NOT NULL DEFAULT false,
  CHECK ((type = 'REVERSAL') = (reverses IS NOT NULL)),
  CHECK (id IS DISTINCT FROM reverses)
);

CREATE TABLE entries (
  sequence bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  journal_id uuid NOT NULL REFERENCES journals(id),
  account_id uuid NOT NULL,
  currency varchar(3) NOT NULL,
  side varchar(6) NOT NULL CHECK (side IN ('DEBIT', 'CREDIT')),
  amount_minor bigint NOT NULL CHECK (amount_minor BETWEEN 1 AND 9000000000000000),
  FOREIGN KEY (account_id, currency) REFERENCES accounts(id, currency)
);
CREATE INDEX journal_entries ON entries(journal_id, sequence);
CREATE INDEX account_history ON entries(account_id, sequence DESC);

CREATE FUNCTION guard_journal() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF TG_OP = 'INSERT' AND NOT NEW.sealed THEN
    RETURN NEW;
  END IF;
  IF TG_OP = 'UPDATE' AND NOT OLD.sealed AND NEW.sealed
      AND ROW(OLD.id, OLD.type, OLD.occurred_at, OLD.request_id, OLD.reverses)
          IS NOT DISTINCT FROM ROW(NEW.id, NEW.type, NEW.occurred_at, NEW.request_id, NEW.reverses) THEN
    RETURN NEW;
  END IF;
  RAISE EXCEPTION 'Journal is append-only' USING ERRCODE = '23514';
END
$$;
CREATE TRIGGER journal_append_only BEFORE INSERT OR UPDATE OR DELETE ON journals
  FOR EACH ROW EXECUTE FUNCTION guard_journal();

CREATE FUNCTION guard_entry() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF TG_OP = 'INSERT' THEN
    PERFORM 1 FROM journals WHERE id = NEW.journal_id AND NOT sealed FOR UPDATE;
    IF FOUND THEN
      RETURN NEW;
    END IF;
  END IF;
  RAISE EXCEPTION 'Entries may only be appended to an open journal' USING ERRCODE = '23514';
END
$$;
CREATE TRIGGER entry_append_only BEFORE INSERT OR UPDATE OR DELETE ON entries
  FOR EACH ROW EXECUTE FUNCTION guard_entry();

CREATE FUNCTION reject_journal_truncate() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  RAISE EXCEPTION 'Journal storage cannot be truncated' USING ERRCODE = '23514';
END
$$;
CREATE TRIGGER journal_no_truncate BEFORE TRUNCATE ON journals
  FOR EACH STATEMENT EXECUTE FUNCTION reject_journal_truncate();
CREATE TRIGGER entry_no_truncate BEFORE TRUNCATE ON entries
  FOR EACH STATEMENT EXECUTE FUNCTION reject_journal_truncate();

CREATE FUNCTION validate_journal() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF NOT (SELECT sealed FROM journals WHERE id = NEW.id)
      OR (SELECT count(*) FROM entries WHERE journal_id = NEW.id) < 2
      OR EXISTS (
        SELECT currency FROM entries WHERE journal_id = NEW.id GROUP BY currency
        HAVING sum(CASE WHEN side = 'DEBIT' THEN amount_minor ELSE -amount_minor END) <> 0
      ) THEN
    RAISE EXCEPTION 'Journal must be sealed with at least two entries balanced per currency' USING ERRCODE = '23514';
  END IF;
  IF NEW.reverses IS NOT NULL AND (
      (SELECT type FROM journals WHERE id = NEW.reverses) = 'REVERSAL'
      OR EXISTS (
        WITH original AS (
          SELECT account_id, currency, CASE WHEN side = 'DEBIT' THEN 'CREDIT' ELSE 'DEBIT' END AS side,
                 amount_minor
          FROM entries WHERE journal_id = NEW.reverses
        ), reversal AS (
          SELECT account_id, currency, side, amount_minor FROM entries WHERE journal_id = NEW.id
        )
        (SELECT * FROM original EXCEPT ALL SELECT * FROM reversal)
        UNION ALL
        (SELECT * FROM reversal EXCEPT ALL SELECT * FROM original)
      )
    ) THEN
    RAISE EXCEPTION 'Reversal entries must exactly invert an original journal' USING ERRCODE = '23514';
  END IF;
  RETURN NULL;
END
$$;
CREATE CONSTRAINT TRIGGER journal_valid_at_commit AFTER INSERT ON journals
  DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION validate_journal();

CREATE TABLE holds (
  id uuid PRIMARY KEY,
  account_id uuid NOT NULL,
  owner varchar(64) NOT NULL,
  currency varchar(3) NOT NULL,
  amount_minor bigint NOT NULL CHECK (amount_minor BETWEEN 1 AND 9000000000000000),
  status varchar(8) NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'CAPTURED', 'RELEASED', 'EXPIRED')),
  reserved_minor bigint GENERATED ALWAYS AS (
    CASE WHEN status = 'ACTIVE' THEN amount_minor ELSE 0 END
  ) STORED,
  expires_at timestamptz NOT NULL,
  capture_id uuid UNIQUE REFERENCES journals(id),
  FOREIGN KEY (account_id, currency) REFERENCES accounts(id, currency),
  CHECK ((status = 'CAPTURED') = (capture_id IS NOT NULL))
);
CREATE INDEX active_holds_expiry ON holds(expires_at, id) WHERE status = 'ACTIVE';
CREATE INDEX active_holds_account ON holds(account_id) WHERE status = 'ACTIVE';

CREATE FUNCTION guard_hold_update() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF OLD.status = 'ACTIVE' AND NEW.status <> 'ACTIVE'
      AND ROW(OLD.id, OLD.account_id, OLD.owner, OLD.currency, OLD.amount_minor, OLD.expires_at)
          IS NOT DISTINCT FROM
          ROW(NEW.id, NEW.account_id, NEW.owner, NEW.currency, NEW.amount_minor, NEW.expires_at) THEN
    RETURN NEW;
  END IF;
  RAISE EXCEPTION 'Hold can only enter a terminal state once' USING ERRCODE = '23514';
END
$$;
CREATE TRIGGER hold_transition BEFORE UPDATE ON holds FOR EACH ROW EXECUTE FUNCTION guard_hold_update();

CREATE TABLE idempotency_records (
  client_scope varchar(64) NOT NULL,
  operation varchar(32) NOT NULL,
  key varchar(128) NOT NULL,
  request_hash bytea NOT NULL CHECK (octet_length(request_hash) = 32),
  result jsonb CHECK (jsonb_typeof(result) = 'object'),
  PRIMARY KEY (client_scope, operation, key)
);

CREATE TABLE outbox_events (
  event_id uuid PRIMARY KEY,
  aggregate_id uuid NOT NULL,
  event_type varchar(32) NOT NULL,
  schema_version smallint NOT NULL CHECK (schema_version > 0),
  occurred_at timestamptz NOT NULL,
  payload jsonb NOT NULL CHECK (jsonb_typeof(payload) = 'object'),
  next_attempt_at timestamptz NOT NULL,
  attempts integer NOT NULL DEFAULT 0 CHECK (attempts >= 0),
  lease_token uuid,
  lease_until timestamptz,
  published_at timestamptz,
  failed_at timestamptz,
  last_error varchar(128),
  CHECK ((lease_token IS NULL) = (lease_until IS NULL)),
  CHECK (published_at IS NULL OR failed_at IS NULL),
  CHECK ((published_at IS NULL AND failed_at IS NULL) OR lease_token IS NULL)
);
CREATE INDEX pending_outbox ON outbox_events(next_attempt_at, event_id)
  WHERE published_at IS NULL AND failed_at IS NULL;

CREATE TABLE processed_events (
  event_id uuid PRIMARY KEY,
  processed_at timestamptz NOT NULL
);

CREATE TABLE audit_events (
  event_id uuid PRIMARY KEY REFERENCES processed_events(event_id),
  event_type varchar(32) NOT NULL,
  aggregate_id uuid NOT NULL,
  occurred_at timestamptz NOT NULL,
  schema_version smallint NOT NULL CHECK (schema_version = 1)
);
