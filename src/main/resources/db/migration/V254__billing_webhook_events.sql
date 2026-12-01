-- Kashier billing S3 — webhook receiver: one row per verified Kashier webhook delivery (tenant, transaction, status).
--
-- RECORDS ONLY. Nothing here changes a subscription, period or charge attempt (S4 / S5).
-- NO raw body and NO token is ever stored: only values the x-kashier-signature covers (data.signatureKeys), read
-- through KashierSignatures.WebhookVerification.signed(key). The webhook's top-level "event" is NOT signed, so it is
-- never read from the webhook: `event` is filled by the read-back from Kashier's own order record (the matching
-- transaction's operation: pay / refund / …), NULL until then.
--
-- verify_result: pending (stored, read-back not done yet) → confirmed | mismatch | not_found | ambiguous, written once
-- by KashierWebhookVerifier, guarded by verify_result = 'pending'.

CREATE TABLE billing_webhook_events (
    id                uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id         uuid        NOT NULL REFERENCES tenants(id),
    received_at       timestamptz NOT NULL DEFAULT now(),
    mode              text        NOT NULL CHECK (mode IN ('test', 'live')),
    event             text        CHECK (char_length(event) BETWEEN 1 AND 40),
    status            text        NOT NULL CHECK (char_length(status) BETWEEN 1 AND 40),
    transaction_id    text        NOT NULL CHECK (char_length(transaction_id) BETWEEN 1 AND 128),
    merchant_order_id text        NOT NULL CHECK (char_length(merchant_order_id) BETWEEN 1 AND 64),
    kashier_order_id  text        CHECK (char_length(kashier_order_id) BETWEEN 1 AND 128),
    amount_minor      bigint      CHECK (amount_minor >= 0),
    currency          text        CHECK (char_length(currency) BETWEEN 1 AND 10),
    response_code     text        CHECK (char_length(response_code) BETWEEN 1 AND 40),
    verify_result     text        NOT NULL DEFAULT 'pending'
                          CHECK (verify_result IN ('pending', 'confirmed', 'mismatch', 'not_found', 'ambiguous')),
    verified_at       timestamptz,
    created_at        timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT billing_webhook_events_delivery_key UNIQUE (tenant_id, transaction_id, status),
    CONSTRAINT billing_webhook_events_verified_shape CHECK ((verify_result = 'pending') = (verified_at IS NULL))
);
CREATE INDEX billing_webhook_events_pending_idx
    ON billing_webhook_events (received_at) WHERE verify_result = 'pending';
CREATE INDEX billing_webhook_events_tenant_idx ON billing_webhook_events (tenant_id, received_at);

ALTER TABLE billing_webhook_events ENABLE ROW LEVEL SECURITY;
ALTER TABLE billing_webhook_events FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON billing_webhook_events
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

-- app_user: INSERT / SELECT, and UPDATE of the three read-back columns only. Never DELETE / TRUNCATE.
REVOKE UPDATE, DELETE, TRUNCATE ON billing_webhook_events FROM app_user;
GRANT SELECT, INSERT ON billing_webhook_events TO app_user;
GRANT UPDATE (event, verify_result, verified_at) ON billing_webhook_events TO app_user;
