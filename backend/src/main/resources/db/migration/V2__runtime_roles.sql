-- Least-privilege runtime role. The migration owner keeps DDL; the application gets only what it needs.
DO $$ BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'ledgerflow_app') THEN CREATE ROLE ledgerflow_app NOLOGIN; END IF;
  IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'ledgerflow_reader') THEN CREATE ROLE ledgerflow_reader NOLOGIN; END IF;
  EXECUTE format('REVOKE TEMPORARY ON DATABASE %I FROM PUBLIC', current_database());
END $$;
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
GRANT USAGE ON SCHEMA public TO ledgerflow_app, ledgerflow_reader;

CREATE FUNCTION lock_accounts(p_ids uuid[]) RETURNS void
LANGUAGE sql SECURITY DEFINER SET search_path = public, pg_temp AS $$
  SELECT id FROM ledger_account WHERE id = ANY(p_ids) ORDER BY id FOR UPDATE;
$$;

-- The only way the application can write the journal. Each type is restricted to its legal account pair
-- and, where there is a business record, to that record's parties and amount.
CREATE FUNCTION post_journal(p_type text, p_ref uuid, p_debit uuid, p_credit uuid, p_amount bigint,
                             p_event text, p_correlation uuid) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path = public, pg_temp AS $$
DECLARE d ledger_account; c ledger_account; p payment; j uuid := gen_random_uuid(); ok boolean := false;
BEGIN
  PERFORM lock_accounts(ARRAY[p_debit, p_credit]);
  SELECT * INTO d FROM ledger_account WHERE id = p_debit;
  SELECT * INTO c FROM ledger_account WHERE id = p_credit;
  IF p_type IN ('AUTH','CAPTURE','RELEASE') THEN
    SELECT * INTO p FROM payment WHERE id = p_ref;
    ok := p.id IS NOT NULL AND p.amount = p_amount AND CASE p_type
      WHEN 'AUTH' THEN p.status = 'CREATED' AND d.kind = 'CUSTOMER_AVAILABLE' AND c.kind = 'CUSTOMER_HELD'
                       AND d.owner_id = p.customer_id AND c.owner_id = p.customer_id
      WHEN 'CAPTURE' THEN p.status = 'AUTHORIZED' AND d.kind = 'CUSTOMER_HELD' AND c.kind = 'MERCHANT_PAYABLE'
                       AND d.owner_id = p.customer_id AND c.owner_id = p.merchant_id
      ELSE p.status = 'AUTHORIZED' AND d.kind = 'CUSTOMER_HELD' AND c.kind = 'CUSTOMER_AVAILABLE'
                       AND d.owner_id = p.customer_id AND c.owner_id = p.customer_id END;
  ELSIF p_type = 'REFUND' THEN
    ok := d.kind = 'MERCHANT_PAYABLE' AND c.kind = 'CUSTOMER_AVAILABLE' AND EXISTS (
      SELECT 1 FROM refund r JOIN payment x ON x.id = r.payment_id
      WHERE r.id = p_ref AND r.amount = p_amount AND x.merchant_id = d.owner_id AND x.customer_id = c.owner_id);
  ELSIF p_type = 'FUND' THEN
    ok := d.kind = 'SANDBOX_CASH' AND c.kind = 'CUSTOMER_AVAILABLE';
  ELSIF p_type = 'TRANSFER' THEN
    ok := d.kind = 'CUSTOMER_AVAILABLE' AND c.kind = 'CUSTOMER_AVAILABLE' AND d.owner_id <> c.owner_id;
  END IF;
  IF ok IS NOT TRUE THEN RAISE EXCEPTION 'posting rejected: invalid % journal', p_type; END IF;

  INSERT INTO journal (id, type, business_ref) VALUES (j, p_type, p_ref);
  INSERT INTO journal_entry (journal_id, account_id, direction, amount) VALUES (j, p_debit, 'D', p_amount);
  INSERT INTO journal_entry (journal_id, account_id, direction, amount) VALUES (j, p_credit, 'C', p_amount);
  INSERT INTO outbox_event (id, journal_id, aggregate_id, type, correlation_id, payload)
  VALUES (gen_random_uuid(), j, p_ref, p_event, p_correlation,
          jsonb_build_object('journalId', j, 'amountMinor', p_amount::text, 'currency', 'INR'));
  RETURN j;
END $$;

ALTER FUNCTION payment_state() SECURITY DEFINER SET search_path = public, pg_temp;
ALTER FUNCTION apply_entry() SET search_path = public, pg_temp;
ALTER FUNCTION check_balanced() SET search_path = public, pg_temp;

-- A payment cannot commit in a state its postings and refunds do not support.
CREATE FUNCTION check_payment_postings() RETURNS trigger LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
DECLARE p payment; a boolean; cap boolean; rel boolean; refunded numeric;
BEGIN
  SELECT * INTO p FROM payment WHERE id = NEW.id;
  SELECT coalesce(bool_or(type = 'AUTH'), false), coalesce(bool_or(type = 'CAPTURE'), false),
         coalesce(bool_or(type = 'RELEASE'), false) INTO a, cap, rel FROM journal WHERE business_ref = p.id;
  SELECT coalesce(sum(amount), 0) INTO refunded FROM refund WHERE payment_id = p.id;
  IF refunded <> p.refunded_amount OR NOT (CASE
       WHEN p.status IN ('CREATED','DECLINED') THEN NOT a AND NOT cap AND NOT rel AND refunded = 0
       WHEN p.status = 'AUTHORIZED' THEN a AND NOT cap AND NOT rel AND refunded = 0
       WHEN p.status = 'CAPTURED' THEN cap AND NOT rel AND refunded = 0
       WHEN p.status = 'PARTIALLY_REFUNDED' THEN cap AND refunded > 0 AND refunded < p.amount
       WHEN p.status = 'REFUNDED' THEN cap AND refunded = p.amount
       ELSE NOT cap AND a = rel AND refunded = 0 END) THEN
    RAISE EXCEPTION 'payment % state is inconsistent with its postings', p.id;
  END IF;
  RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER payment_consistent AFTER INSERT OR UPDATE ON payment
  DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION check_payment_postings();

CREATE FUNCTION check_refund_posted() RETURNS trigger LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM journal WHERE type = 'REFUND' AND business_ref = NEW.id)
     OR (SELECT coalesce(sum(amount), 0) FROM refund WHERE payment_id = NEW.payment_id)
        <> (SELECT refunded_amount FROM payment WHERE id = NEW.payment_id) THEN
    RAISE EXCEPTION 'refund % is not reflected in the ledger', NEW.id;
  END IF;
  RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER refund_posted AFTER INSERT ON refund
  DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION check_refund_posted();
CREATE TRIGGER refund_immutable BEFORE UPDATE OR DELETE ON refund FOR EACH ROW EXECUTE FUNCTION reject_mutation();
CREATE TRIGGER transition_immutable BEFORE UPDATE OR DELETE ON payment_transition
  FOR EACH ROW EXECUTE FUNCTION reject_mutation();

REVOKE EXECUTE ON ALL FUNCTIONS IN SCHEMA public FROM PUBLIC;
GRANT EXECUTE ON FUNCTION lock_accounts(uuid[]), post_journal(text,uuid,uuid,uuid,bigint,text,uuid) TO ledgerflow_app;

GRANT SELECT ON app_user, access_token, ledger_account, journal, journal_entry, payment, payment_transition,
  refund, idempotency_record, outbox_event, audit_event TO ledgerflow_app;
GRANT INSERT ON app_user, access_token, payment, refund, idempotency_record, outbox_event, audit_event TO ledgerflow_app;
GRANT INSERT (id, owner_id, kind, classification, normal_side) ON ledger_account TO ledgerflow_app;
GRANT UPDATE (status) ON app_user TO ledgerflow_app;
GRANT DELETE ON access_token TO ledgerflow_app;
GRANT UPDATE (status, failure_reason, refunded_amount) ON payment TO ledgerflow_app;
GRANT UPDATE (response) ON idempotency_record TO ledgerflow_app;
GRANT UPDATE (published_at, attempts, claimed_until) ON outbox_event TO ledgerflow_app;
GRANT USAGE ON ALL SEQUENCES IN SCHEMA public TO ledgerflow_app;

GRANT SELECT ON ledger_account, journal, journal_entry, payment, payment_transition, refund, outbox_event,
  audit_event TO ledgerflow_reader;
GRANT SELECT (id, username, role, status) ON app_user TO ledgerflow_reader;
