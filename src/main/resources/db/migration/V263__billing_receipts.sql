-- Kashier billing S5b — payment receipts (one per successful charge) + the gap-free receipt number counter.
--
-- 1. billing_receipt_counters — GLOBAL (no tenant): one row per series ('live-2026', 'test-2026'; the year is the
--    Cairo year of the payment). The number is taken INSIDE the settle transaction (BillingReceipts, under a
--    SAVEPOINT): INSERT … ON CONFLICT (series) DO UPDATE SET last_number = last_number + 1 RETURNING last_number.
--    The row lock serialises concurrent settles and a rollback gives the number back — gap-free (a SEQUENCE is not).
--    A trigger allows exactly: INSERT with last_number = 1, UPDATE to OLD.last_number + 1 (series unchanged), and
--    refuses DELETE / TRUNCATE — even for the owner. RLS forced; the policies allow exactly what the grants allow
--    (SELECT / INSERT / UPDATE of last_number). Counts only, never a tenant row.
-- 2. billing_receipts — tenant table (RLS NULLIF). ONE per succeeded attempt (UNIQUE attempt_id), a SNAPSHOT of what was
--    paid (plan, period, amount, card brand + last 4, Kashier transaction id) so a later card / plan change never
--    alters it; immutable except the email send columns (trigger). Never a card token, agreement id or Kashier body.
--    app_user: SELECT, INSERT, UPDATE of the send columns only; no DELETE / TRUNCATE.
--    Send state: queued → sending (claimed, committed) → sent | failed (definite: retried by the sweep, ≤ 5 attempts)
--    | unknown (stuck in 'sending' 15 min — never re-sent, operators alerted).
-- No backfill: charges settled before this migration get no receipt (the sweep's cutoff is this script's
-- installed_on in flyway_schema_history).

CREATE TABLE billing_receipt_counters (
    series      text   PRIMARY KEY CHECK (series ~ '^(live|test)-[0-9]{4}$'),
    last_number bigint NOT NULL CHECK (last_number >= 1)
);

CREATE FUNCTION billing_receipt_counters_guard() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.last_number <> 1 THEN
            RAISE EXCEPTION 'billing_receipt_counters: a new series starts at 1' USING ERRCODE = 'check_violation';
        END IF;
        RETURN NEW;
    ELSIF TG_OP = 'UPDATE' THEN
        IF NEW.series <> OLD.series OR NEW.last_number <> OLD.last_number + 1 THEN
            RAISE EXCEPTION 'billing_receipt_counters: a number only ever moves up by one' USING ERRCODE = 'check_violation';
        END IF;
        RETURN NEW;
    END IF;
    RAISE EXCEPTION 'billing_receipt_counters: rows are never deleted' USING ERRCODE = 'check_violation';
END;
$$;

CREATE TRIGGER billing_receipt_counters_guard
    BEFORE INSERT OR UPDATE OR DELETE ON billing_receipt_counters
    FOR EACH ROW EXECUTE FUNCTION billing_receipt_counters_guard();
CREATE TRIGGER billing_receipt_counters_no_truncate
    BEFORE TRUNCATE ON billing_receipt_counters
    FOR EACH STATEMENT EXECUTE FUNCTION billing_receipt_counters_guard();

ALTER TABLE billing_receipt_counters ENABLE ROW LEVEL SECURITY;
ALTER TABLE billing_receipt_counters FORCE ROW LEVEL SECURITY;
CREATE POLICY billing_receipt_counters_select ON billing_receipt_counters FOR SELECT USING (true);
CREATE POLICY billing_receipt_counters_insert ON billing_receipt_counters FOR INSERT WITH CHECK (true);
CREATE POLICY billing_receipt_counters_update ON billing_receipt_counters FOR UPDATE USING (true) WITH CHECK (true);

REVOKE ALL ON billing_receipt_counters FROM PUBLIC;
REVOKE ALL ON billing_receipt_counters FROM app_user;
GRANT SELECT, INSERT ON billing_receipt_counters TO app_user;
GRANT UPDATE (last_number) ON billing_receipt_counters TO app_user;

ALTER TABLE billing_charge_attempts
    ADD CONSTRAINT billing_charge_attempts_id_tenant_key UNIQUE (id, tenant_id);

CREATE TABLE billing_receipts (
    id                uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id         uuid        NOT NULL REFERENCES tenants(id),
    attempt_id        uuid        NOT NULL,
    mode              text        NOT NULL CHECK (mode IN ('test', 'live')),
    series            text        NOT NULL CHECK (series ~ '^(live|test)-[0-9]{4}$'),
    seq               bigint      NOT NULL CHECK (seq >= 1),
    receipt_number    text        NOT NULL CHECK (receipt_number ~ '^TRC-(TEST-)?[0-9]{4}-[0-9]{6,}$'),
    kind              text        NOT NULL CHECK (kind IN ('first', 'renewal')),
    paid_at           timestamptz NOT NULL,
    issued_at         timestamptz NOT NULL DEFAULT now(),
    -- the snapshot: nullable on purpose — a missing detail must never stop a receipt (or a settle)
    plan_code         text,
    interval          text,
    period_start      timestamptz,
    period_end        timestamptz,
    amount_minor      bigint      NOT NULL CHECK (amount_minor >= 0),
    currency          text        NOT NULL,
    card_brand        text,
    card_last4        text,
    payment_reference text,
    billed_to         text,
    -- the email
    send_status       text        NOT NULL DEFAULT 'queued'
                          CHECK (send_status IN ('queued', 'sending', 'sent', 'failed', 'unknown')),
    send_attempts     integer     NOT NULL DEFAULT 0 CHECK (send_attempts >= 0),
    send_started_at   timestamptz,
    sent_at           timestamptz,
    last_send_error   text        CHECK (char_length(last_send_error) <= 200),
    CONSTRAINT billing_receipts_attempt_key UNIQUE (attempt_id),
    CONSTRAINT billing_receipts_number_key UNIQUE (receipt_number),
    CONSTRAINT billing_receipts_series_seq_key UNIQUE (series, seq),
    CONSTRAINT billing_receipts_attempt_fk FOREIGN KEY (attempt_id, tenant_id)
        REFERENCES billing_charge_attempts (id, tenant_id),
    CONSTRAINT billing_receipts_sent_shape CHECK ((send_status = 'sent') = (sent_at IS NOT NULL))
);
CREATE INDEX billing_receipts_tenant_idx ON billing_receipts (tenant_id, issued_at);
CREATE INDEX billing_receipts_send_open_idx ON billing_receipts (issued_at)
    WHERE send_status IN ('queued', 'sending', 'failed');

CREATE FUNCTION billing_receipts_immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.id, NEW.tenant_id, NEW.attempt_id, NEW.mode, NEW.series, NEW.seq, NEW.receipt_number, NEW.kind,
        NEW.paid_at, NEW.issued_at, NEW.plan_code, NEW.interval, NEW.period_start, NEW.period_end, NEW.amount_minor,
        NEW.currency, NEW.card_brand, NEW.card_last4, NEW.payment_reference, NEW.billed_to)
       IS DISTINCT FROM
       (OLD.id, OLD.tenant_id, OLD.attempt_id, OLD.mode, OLD.series, OLD.seq, OLD.receipt_number, OLD.kind,
        OLD.paid_at, OLD.issued_at, OLD.plan_code, OLD.interval, OLD.period_start, OLD.period_end, OLD.amount_minor,
        OLD.currency, OLD.card_brand, OLD.card_last4, OLD.payment_reference, OLD.billed_to) THEN
        RAISE EXCEPTION 'billing_receipts: a receipt is never changed (only its email send state)'
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER billing_receipts_immutable
    BEFORE UPDATE ON billing_receipts
    FOR EACH ROW EXECUTE FUNCTION billing_receipts_immutable();

ALTER TABLE billing_receipts ENABLE ROW LEVEL SECURITY;
ALTER TABLE billing_receipts FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON billing_receipts
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

REVOKE ALL ON billing_receipts FROM PUBLIC;
REVOKE ALL ON billing_receipts FROM app_user;
GRANT SELECT, INSERT ON billing_receipts TO app_user;
GRANT UPDATE (send_status, send_attempts, send_started_at, sent_at, last_send_error) ON billing_receipts TO app_user;

COMMENT ON TABLE billing_receipts IS
    'S5b: one payment receipt per succeeded charge attempt (snapshot, immutable except the email send columns). '
    'Written only by billing.receipt.BillingReceipts (issue) and BillingReceiptSender (send state).';
COMMENT ON TABLE billing_receipt_counters IS
    'S5b: gap-free receipt numbers per series (live|test-YYYY, Cairo year). Only +1 steps (trigger).';
