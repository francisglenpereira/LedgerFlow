ALTER TABLE outbox_event
  ADD COLUMN next_attempt_at timestamptz NOT NULL DEFAULT now(),
  ADD COLUMN last_error text,
  ADD COLUMN dead_at timestamptz;
CREATE INDEX ON outbox_event (next_attempt_at) WHERE published_at IS NULL AND dead_at IS NULL;
CREATE INDEX ON outbox_event (aggregate_id);

CREATE TABLE processed_event (consumer text NOT NULL, event_id uuid NOT NULL,
  processed_at timestamptz NOT NULL DEFAULT now(), PRIMARY KEY (consumer, event_id));
CREATE TABLE event_log (event_id uuid PRIMARY KEY, aggregate_id uuid NOT NULL, type text NOT NULL,
  correlation_id uuid NOT NULL, occurred_at timestamptz NOT NULL, consumed_at timestamptz NOT NULL DEFAULT clock_timestamp());
CREATE INDEX ON event_log (aggregate_id);
CREATE TABLE dead_letter (id bigserial PRIMARY KEY, source text NOT NULL, event_id uuid, error text NOT NULL,
  payload text, at timestamptz NOT NULL DEFAULT now());

-- Internal view of external settlement.
CREATE TABLE settlement (payment_id uuid PRIMARY KEY REFERENCES payment, amount bigint NOT NULL,
  status text NOT NULL CHECK (status IN ('PENDING','ACCEPTED','SETTLED','DECLINED','FAILED')),
  submitted boolean NOT NULL DEFAULT false, attempts int NOT NULL DEFAULT 0,
  next_attempt_at timestamptz NOT NULL DEFAULT now(), last_error text,
  created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now());

-- Tables below belong to the SIMULATED processor (its "statement"), kept apart from the ledger.
CREATE TABLE processor_plan (payment_id uuid PRIMARY KEY, behaviour text NOT NULL, calls int NOT NULL DEFAULT 0);
CREATE TABLE processor_record (id bigserial PRIMARY KEY, payment_id uuid NOT NULL, amount bigint NOT NULL,
  status text NOT NULL, at timestamptz NOT NULL DEFAULT now());
CREATE INDEX ON processor_record (payment_id);
CREATE TABLE processor_callback (id bigserial PRIMARY KEY, event_id uuid NOT NULL, payment_id uuid NOT NULL,
  status text NOT NULL, amount bigint NOT NULL, deliver_at timestamptz NOT NULL, delivered_at timestamptz,
  attempts int NOT NULL DEFAULT 0, last_error text, dead boolean NOT NULL DEFAULT false);

CREATE TABLE webhook_event (event_id uuid PRIMARY KEY, payment_id uuid NOT NULL, status text NOT NULL,
  outcome text NOT NULL CHECK (outcome IN ('APPLIED','STALE','REJECTED')),
  detail text, received_at timestamptz NOT NULL DEFAULT clock_timestamp(), duplicates int NOT NULL DEFAULT 0);

CREATE TABLE discrepancy (id uuid PRIMARY KEY, type text NOT NULL, severity text NOT NULL, subject_id text NOT NULL,
  status text NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN','ACKNOWLEDGED','RESOLVED')),
  evidence text NOT NULL, next_action text NOT NULL, note text,
  first_seen timestamptz NOT NULL DEFAULT now(), last_seen timestamptz NOT NULL DEFAULT now(), resolved_at timestamptz);
CREATE UNIQUE INDEX ON discrepancy (type, subject_id) WHERE status <> 'RESOLVED';

CREATE TABLE lab_run (seq bigserial PRIMARY KEY, id uuid NOT NULL UNIQUE, scenario text NOT NULL, status text NOT NULL,
  report text NOT NULL, previous_checksum text, checksum text NOT NULL, created_at timestamptz NOT NULL DEFAULT now());
CREATE TRIGGER lab_run_immutable BEFORE UPDATE OR DELETE ON lab_run FOR EACH ROW EXECUTE FUNCTION reject_mutation();

GRANT SELECT, INSERT ON processed_event, event_log, dead_letter, settlement, processor_plan, processor_record,
  processor_callback, webhook_event, discrepancy, lab_run TO ledgerflow_app;
GRANT UPDATE (status, submitted, attempts, next_attempt_at, last_error, updated_at) ON settlement TO ledgerflow_app;
GRANT UPDATE ON processor_plan, processor_record, processor_callback TO ledgerflow_app;
GRANT UPDATE (outcome, detail, duplicates) ON webhook_event TO ledgerflow_app;
GRANT UPDATE (status, evidence, note, last_seen, resolved_at) ON discrepancy TO ledgerflow_app;
GRANT UPDATE (next_attempt_at, last_error, dead_at) ON outbox_event TO ledgerflow_app;
GRANT USAGE ON ALL SEQUENCES IN SCHEMA public TO ledgerflow_app;
GRANT SELECT ON event_log, dead_letter, settlement, processor_record, webhook_event, discrepancy TO ledgerflow_reader;
