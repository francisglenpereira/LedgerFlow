CREATE TABLE app_user (
  id uuid PRIMARY KEY,
  username text NOT NULL UNIQUE,
  password_hash text NOT NULL,
  role text NOT NULL CHECK (role IN ('CUSTOMER','MERCHANT','OPERATIONS','AUDITOR','ADMIN')),
  status text NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE','SUSPENDED')),
  created_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE access_token (
  token_hash text PRIMARY KEY,
  user_id uuid NOT NULL REFERENCES app_user,
  expires_at timestamptz NOT NULL
);

CREATE TABLE ledger_account (
  id uuid PRIMARY KEY,
  owner_id uuid REFERENCES app_user,
  kind text NOT NULL CHECK (kind IN ('CUSTOMER_AVAILABLE','CUSTOMER_HELD','MERCHANT_PAYABLE','SANDBOX_CASH')),
  classification text NOT NULL CHECK (classification IN ('ASSET','LIABILITY','REVENUE','EXPENSE','EQUITY')),
  normal_side char(1) NOT NULL CHECK (normal_side IN ('D','C')),
  currency char(3) NOT NULL DEFAULT 'INR' CHECK (currency = 'INR'),
  balance bigint NOT NULL DEFAULT 0 CHECK (balance >= 0),
  UNIQUE (owner_id, kind),
  UNIQUE (id, currency)
);
INSERT INTO ledger_account (id, kind, classification, normal_side)
VALUES ('00000000-0000-0000-0000-000000000001', 'SANDBOX_CASH', 'ASSET', 'D');

CREATE TABLE journal (
  id uuid PRIMARY KEY,
  type text NOT NULL CHECK (type IN ('FUND','TRANSFER','AUTH','CAPTURE','RELEASE','REFUND')),
  business_ref uuid NOT NULL,
  posted_at timestamptz NOT NULL DEFAULT now(),
  created_txid bigint NOT NULL DEFAULT txid_current(),
  UNIQUE (type, business_ref)
);
CREATE TABLE journal_entry (
  id bigserial PRIMARY KEY,
  journal_id uuid NOT NULL REFERENCES journal,
  account_id uuid NOT NULL,
  direction char(1) NOT NULL CHECK (direction IN ('D','C')),
  amount bigint NOT NULL CHECK (amount > 0),
  currency char(3) NOT NULL DEFAULT 'INR' CHECK (currency = 'INR'),
  FOREIGN KEY (account_id, currency) REFERENCES ledger_account (id, currency)
);
CREATE INDEX ON journal_entry (journal_id);
CREATE INDEX ON journal_entry (account_id);

CREATE FUNCTION reject_mutation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN RAISE EXCEPTION '% is append-only', TG_TABLE_NAME; END $$;

CREATE TRIGGER journal_immutable BEFORE UPDATE OR DELETE ON journal FOR EACH ROW EXECUTE FUNCTION reject_mutation();
CREATE TRIGGER journal_no_truncate BEFORE TRUNCATE ON journal EXECUTE FUNCTION reject_mutation();
CREATE TRIGGER entry_immutable BEFORE UPDATE OR DELETE ON journal_entry FOR EACH ROW EXECUTE FUNCTION reject_mutation();
CREATE TRIGGER entry_no_truncate BEFORE TRUNCATE ON journal_entry EXECUTE FUNCTION reject_mutation();

-- Entries may only be added in the transaction that created their journal. Also maintains the balance projection.
CREATE FUNCTION apply_entry() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF (SELECT created_txid FROM journal WHERE id = NEW.journal_id) <> txid_current() THEN
    RAISE EXCEPTION 'journal % is already posted', NEW.journal_id;
  END IF;
  UPDATE ledger_account
     SET balance = balance + CASE WHEN normal_side = NEW.direction THEN NEW.amount ELSE -NEW.amount END
   WHERE id = NEW.account_id;
  RETURN NEW;
END $$;
CREATE TRIGGER entry_apply AFTER INSERT ON journal_entry FOR EACH ROW EXECUTE FUNCTION apply_entry();

CREATE FUNCTION guard_balance() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF NEW.balance <> OLD.balance AND pg_trigger_depth() < 2 THEN
    RAISE EXCEPTION 'balances change only through journal entries';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER account_guard BEFORE UPDATE ON ledger_account FOR EACH ROW EXECUTE FUNCTION guard_balance();

CREATE FUNCTION check_balanced() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE jid uuid; n int; diff numeric;
BEGIN
  IF TG_TABLE_NAME = 'journal' THEN jid := NEW.id; ELSE jid := NEW.journal_id; END IF;
  SELECT count(*), coalesce(sum(CASE direction WHEN 'D' THEN amount ELSE -amount END), 0)
    INTO n, diff FROM journal_entry WHERE journal_id = jid;
  IF n < 2 OR diff <> 0 THEN
    RAISE EXCEPTION 'unbalanced journal %', jid;
  END IF;
  RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER journal_balanced AFTER INSERT ON journal
  DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION check_balanced();
CREATE CONSTRAINT TRIGGER entry_balanced AFTER INSERT ON journal_entry
  DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION check_balanced();

CREATE TABLE payment (
  id uuid PRIMARY KEY,
  customer_id uuid NOT NULL REFERENCES app_user,
  merchant_id uuid NOT NULL REFERENCES app_user,
  amount bigint NOT NULL CHECK (amount > 0),
  refunded_amount bigint NOT NULL DEFAULT 0 CHECK (refunded_amount >= 0 AND refunded_amount <= amount),
  status text NOT NULL CHECK (status IN ('CREATED','AUTHORIZED','CAPTURED','DECLINED','CANCELLED','EXPIRED','PARTIALLY_REFUNDED','REFUNDED')),
  failure_reason text,
  expires_at timestamptz NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX ON payment (customer_id, created_at);
CREATE INDEX ON payment (merchant_id, created_at);
CREATE INDEX ON payment (expires_at) WHERE status IN ('CREATED','AUTHORIZED');

CREATE TABLE payment_transition (
  id bigserial PRIMARY KEY,
  payment_id uuid NOT NULL REFERENCES payment,
  from_status text,
  to_status text NOT NULL,
  at timestamptz NOT NULL DEFAULT clock_timestamp()
);

CREATE FUNCTION payment_state() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF TG_OP = 'INSERT' THEN
    IF NEW.status <> 'CREATED' THEN RAISE EXCEPTION 'payments start as CREATED'; END IF;
    INSERT INTO payment_transition (payment_id, to_status) VALUES (NEW.id, NEW.status);
    RETURN NULL;
  END IF;
  IF NEW.amount <> OLD.amount OR NEW.customer_id <> OLD.customer_id OR NEW.merchant_id <> OLD.merchant_id THEN
    RAISE EXCEPTION 'payment terms are immutable';
  END IF;
  IF NEW.status <> OLD.status THEN
    IF (OLD.status, NEW.status) NOT IN (
      ('CREATED','AUTHORIZED'), ('CREATED','DECLINED'), ('CREATED','CANCELLED'), ('CREATED','EXPIRED'),
      ('AUTHORIZED','CAPTURED'), ('AUTHORIZED','CANCELLED'), ('AUTHORIZED','EXPIRED'),
      ('CAPTURED','PARTIALLY_REFUNDED'), ('CAPTURED','REFUNDED'), ('PARTIALLY_REFUNDED','REFUNDED')) THEN
      RAISE EXCEPTION 'illegal payment transition % -> %', OLD.status, NEW.status;
    END IF;
    INSERT INTO payment_transition (payment_id, from_status, to_status) VALUES (NEW.id, OLD.status, NEW.status);
  END IF;
  RETURN NULL;
END $$;
CREATE TRIGGER payment_state AFTER INSERT OR UPDATE ON payment FOR EACH ROW EXECUTE FUNCTION payment_state();

CREATE TABLE refund (
  id uuid PRIMARY KEY,
  payment_id uuid NOT NULL REFERENCES payment,
  amount bigint NOT NULL CHECK (amount > 0),
  reason text NOT NULL,
  status text NOT NULL CHECK (status = 'COMPLETED'),
  created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE idempotency_record (
  caller_id uuid NOT NULL,
  operation text NOT NULL,
  idem_key text NOT NULL,
  fingerprint text NOT NULL,
  response text,
  created_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (caller_id, operation, idem_key)
);

CREATE TABLE outbox_event (
  id uuid PRIMARY KEY,
  journal_id uuid UNIQUE REFERENCES journal,
  aggregate_id uuid NOT NULL,
  type text NOT NULL,
  schema_version int NOT NULL DEFAULT 1,
  correlation_id uuid NOT NULL,
  payload jsonb NOT NULL,
  occurred_at timestamptz NOT NULL DEFAULT now(),
  published_at timestamptz,
  attempts int NOT NULL DEFAULT 0,
  claimed_until timestamptz
);

CREATE TABLE audit_event (
  id bigserial PRIMARY KEY,
  actor_id uuid NOT NULL,
  action text NOT NULL,
  target_id uuid,
  at timestamptz NOT NULL DEFAULT now()
);
CREATE TRIGGER audit_immutable BEFORE UPDATE OR DELETE ON audit_event FOR EACH ROW EXECUTE FUNCTION reject_mutation();
