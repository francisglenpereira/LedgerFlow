-- V2 checked payment/posting consistency only when a payment row was written, so the runtime role could call
-- post_journal for AUTH, CAPTURE or RELEASE and commit without changing the payment. Run the same check for
-- those journals too. Additive: existing rows are not touched.
CREATE OR REPLACE FUNCTION check_payment_postings() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
DECLARE p payment; target uuid; a boolean; cap boolean; rel boolean; refunded numeric;
BEGIN
  IF TG_TABLE_NAME = 'payment' THEN target := NEW.id; ELSE target := NEW.business_ref; END IF;
  SELECT * INTO p FROM payment WHERE id = target;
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

CREATE CONSTRAINT TRIGGER journal_matches_payment AFTER INSERT ON journal
  DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.type IN ('AUTH','CAPTURE','RELEASE'))
  EXECUTE FUNCTION check_payment_postings();

-- The check above looks postings and refunds up by payment id; UNIQUE (type, business_ref) cannot serve that.
CREATE INDEX journal_business_ref_idx ON journal (business_ref);
CREATE INDEX refund_payment_idx ON refund (payment_id);
