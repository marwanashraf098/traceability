-- ============================================================
-- V251 — Kashier billing S1: the billing schema. Tables, RLS, privileges and the plan catalog only.
-- No endpoint, client, job or UI reads or writes these yet (S2+). Nothing a merchant can see.
--
-- Money: every amount is bigint MINOR units (piastres): 999 EGP = 99900. Kashier takes major units (whole EGP,
-- up to 2 decimals); the conversion happens at the Kashier boundary only (S2), never here.
--
-- V1__baseline's default privileges grant app_user SELECT / INSERT / UPDATE / DELETE on every future table, so each
-- table below takes away explicitly what app_user must not do.
--
-- tenants.plan / tenants.status are NOT touched (deprecated by comment below; billing state lives in
-- billing_subscriptions).
-- ============================================================

-- ---- 1. billing_plans — global catalog, no tenant_id, no RLS -------------------------------------------------
-- A price change is a NEW version row, never an UPDATE: the trigger below refuses changes to anything but `active`,
-- even for the owner. limits: null = unlimited. Prices are VAT-inclusive.
CREATE TABLE billing_plans (
    id          uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    code        text        NOT NULL CHECK (code IN ('free', 'plus', 'pro', 'max')),
    interval    text        NOT NULL CHECK (interval IN ('month', 'year')),
    version     integer     NOT NULL CHECK (version >= 1),
    amount_minor bigint     NOT NULL CHECK (amount_minor >= 0),
    currency    text        NOT NULL DEFAULT 'EGP' CHECK (currency = 'EGP'),
    limits      jsonb       NOT NULL,
    features    jsonb       NOT NULL,
    active      boolean     NOT NULL DEFAULT true,
    created_at  timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT billing_plans_code_interval_version_key UNIQUE (code, interval, version),
    CONSTRAINT billing_plans_limits_shape CHECK (
        jsonb_typeof(limits) = 'object'
        AND limits ?& ARRAY['pieces', 'users', 'locations']
        AND jsonb_typeof(limits -> 'pieces')    IN ('number', 'null')
        AND jsonb_typeof(limits -> 'users')     IN ('number', 'null')
        AND jsonb_typeof(limits -> 'locations') IN ('number', 'null')),
    CONSTRAINT billing_plans_features_shape CHECK (
        jsonb_typeof(features) = 'object'
        AND features ?& ARRAY['analytics', 'bazar_pos', 'returns_portal']
        AND jsonb_typeof(features -> 'analytics')      = 'boolean'
        AND jsonb_typeof(features -> 'bazar_pos')      = 'boolean'
        AND jsonb_typeof(features -> 'returns_portal') = 'boolean')
);

REVOKE INSERT, UPDATE, DELETE, TRUNCATE ON billing_plans FROM app_user;

CREATE FUNCTION billing_plans_immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'billing_plans rows are never deleted (deactivate with active = false)';
    END IF;
    IF (NEW.id, NEW.code, NEW.interval, NEW.version, NEW.amount_minor, NEW.currency, NEW.limits, NEW.features,
        NEW.created_at)
       IS DISTINCT FROM
       (OLD.id, OLD.code, OLD.interval, OLD.version, OLD.amount_minor, OLD.currency, OLD.limits, OLD.features,
        OLD.created_at) THEN
        RAISE EXCEPTION 'billing_plans: a price or plan change is a new version row, never an UPDATE (only active may change)';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER billing_plans_immutable BEFORE UPDATE OR DELETE ON billing_plans
    FOR EACH ROW EXECUTE FUNCTION billing_plans_immutable();

-- Plan catalog (decided by the partners 2026-11-30). Yearly = 10 × monthly. Free has one row (month, 0).
INSERT INTO billing_plans (code, interval, version, amount_minor, limits, features) VALUES
    ('free', 'month', 1,       0, '{"pieces": 150,  "users": 1,    "locations": 1}',
                                  '{"analytics": false, "bazar_pos": false, "returns_portal": true}'),
    ('plus', 'month', 1,   99900, '{"pieces": 1000, "users": 2,    "locations": 1}',
                                  '{"analytics": false, "bazar_pos": false, "returns_portal": true}'),
    ('plus', 'year',  1,  999000, '{"pieces": 1000, "users": 2,    "locations": 1}',
                                  '{"analytics": false, "bazar_pos": false, "returns_portal": true}'),
    ('pro',  'month', 1,  119900, '{"pieces": 5000, "users": 5,    "locations": 3}',
                                  '{"analytics": true,  "bazar_pos": true,  "returns_portal": true}'),
    ('pro',  'year',  1, 1199000, '{"pieces": 5000, "users": 5,    "locations": 3}',
                                  '{"analytics": true,  "bazar_pos": true,  "returns_portal": true}'),
    ('max',  'month', 1,  249900, '{"pieces": null, "users": null, "locations": null}',
                                  '{"analytics": true,  "bazar_pos": true,  "returns_portal": true}'),
    ('max',  'year',  1, 2499000, '{"pieces": null, "users": null, "locations": null}',
                                  '{"analytics": true,  "bazar_pos": true,  "returns_portal": true}');

-- ---- 2. billing_customers — our Kashier customer reference, one per tenant and mode --------------------------
CREATE TABLE billing_customers (
    tenant_id          uuid        NOT NULL REFERENCES tenants(id),
    mode               text        NOT NULL CHECK (mode IN ('test', 'live')),
    customer_reference text        NOT NULL,
    created_at         timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, mode),
    CONSTRAINT billing_customers_reference_key UNIQUE (customer_reference)
);

-- ---- 3. billing_payment_methods — saved card (token + agreement only, both encrypted) ------------------------
-- card_token_encrypted / agreement_id_encrypted are written and read ONLY through BillingCardCipher
-- (EncryptionService's AAD overload, AAD = tenant_id|payment_method_id|mode, the v2 key). Never a card number.
CREATE TABLE billing_payment_methods (
    id                      uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id               uuid        NOT NULL REFERENCES tenants(id),
    mode                    text        NOT NULL CHECK (mode IN ('test', 'live')),
    card_token_encrypted    text        NOT NULL CHECK (card_token_encrypted LIKE 'v2:%'),
    agreement_id_encrypted  text        NOT NULL CHECK (agreement_id_encrypted LIKE 'v2:%'),
    last4                   text        CHECK (last4 ~ '^[0-9]{4}$'),
    brand                   text        CHECK (char_length(brand) <= 40),
    exp_month               smallint    CHECK (exp_month BETWEEN 1 AND 12),
    exp_year                smallint    CHECK (exp_year BETWEEN 2000 AND 2100),
    kashier_session_id      text        CHECK (char_length(kashier_session_id) <= 200),
    status                  text        NOT NULL DEFAULT 'active' CHECK (status IN ('active', 'replaced', 'deleted')),
    created_at              timestamptz NOT NULL DEFAULT now(),
    deleted_at              timestamptz,
    CONSTRAINT billing_payment_methods_deleted_shape CHECK ((status = 'deleted') = (deleted_at IS NOT NULL))
);
CREATE UNIQUE INDEX billing_payment_methods_one_active
    ON billing_payment_methods (tenant_id, mode) WHERE status = 'active';

-- ---- 4. billing_subscriptions — one per tenant; ONE writer: billing.BillingSubscriptionWriter -----------------
-- A trial is the max plan with trial_ends_at (2 weeks, no card); `free` is the state after a trial / cancellation.
CREATE TABLE billing_subscriptions (
    id                    uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id             uuid        NOT NULL REFERENCES tenants(id),
    state                 text        NOT NULL CHECK (state IN ('trialing', 'active', 'past_due', 'free')),
    plan_code             text        NOT NULL,
    interval              text        NOT NULL,
    plan_version          integer     NOT NULL,
    current_period_start  timestamptz,
    current_period_end    timestamptz,
    trial_ends_at         timestamptz,
    cancel_at_period_end  boolean     NOT NULL DEFAULT false,
    scheduled_plan_code   text        CHECK (scheduled_plan_code IN ('free', 'plus', 'pro', 'max')),
    scheduled_interval    text        CHECK (scheduled_interval IN ('month', 'year')),
    past_due_since        timestamptz,
    created_at            timestamptz NOT NULL DEFAULT now(),
    updated_at            timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT billing_subscriptions_tenant_key UNIQUE (tenant_id),
    CONSTRAINT billing_subscriptions_id_tenant_key UNIQUE (id, tenant_id),
    CONSTRAINT billing_subscriptions_plan_fk FOREIGN KEY (plan_code, interval, plan_version)
        REFERENCES billing_plans (code, interval, version),
    CONSTRAINT billing_subscriptions_period_order CHECK (current_period_end > current_period_start),
    CONSTRAINT billing_subscriptions_trial_shape CHECK (state <> 'trialing' OR trial_ends_at IS NOT NULL),
    CONSTRAINT billing_subscriptions_past_due_shape CHECK ((state = 'past_due') = (past_due_since IS NOT NULL)),
    CONSTRAINT billing_subscriptions_scheduled_shape CHECK ((scheduled_plan_code IS NULL) = (scheduled_interval IS NULL))
);

-- ---- 5. billing_periods — one billed period; amount frozen at creation ---------------------------------------
CREATE TABLE billing_periods (
    id              uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id       uuid        NOT NULL REFERENCES tenants(id),
    subscription_id uuid        NOT NULL,
    period_start    timestamptz NOT NULL,
    period_end      timestamptz NOT NULL,
    plan_code       text        NOT NULL,
    interval        text        NOT NULL,
    plan_version    integer     NOT NULL,
    amount_minor    bigint      NOT NULL CHECK (amount_minor >= 0),
    status          text        NOT NULL DEFAULT 'open' CHECK (status IN ('open', 'paid', 'unpaid', 'void')),
    created_at      timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT billing_periods_tenant_start_key UNIQUE (tenant_id, period_start),
    CONSTRAINT billing_periods_id_tenant_key UNIQUE (id, tenant_id),
    CONSTRAINT billing_periods_subscription_fk FOREIGN KEY (subscription_id, tenant_id)
        REFERENCES billing_subscriptions (id, tenant_id),
    CONSTRAINT billing_periods_plan_fk FOREIGN KEY (plan_code, interval, plan_version)
        REFERENCES billing_plans (code, interval, version),
    CONSTRAINT billing_periods_order CHECK (period_end > period_start)
);
CREATE INDEX billing_periods_subscription_idx ON billing_periods (subscription_id, period_start);

-- ---- 6. billing_charge_attempts — one row per Kashier charge ATTEMPT -----------------------------------------
-- Every attempt has its own globally unique merchant_order_id (Kashier replays a failed reference's failure and
-- rejects a paid one). Never re-sent after a timeout / ambiguous result: the order is checked by exact reference.
CREATE TABLE billing_charge_attempts (
    id                uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id         uuid        NOT NULL REFERENCES tenants(id),
    period_id         uuid,
    kind              text        NOT NULL CHECK (kind IN ('first', 'renewal', 'proration', 'card_verify')),
    merchant_order_id text        NOT NULL CHECK (char_length(merchant_order_id) BETWEEN 1 AND 100),
    amount_minor      bigint      NOT NULL CHECK (amount_minor >= 0),
    currency          text        NOT NULL DEFAULT 'EGP' CHECK (currency = 'EGP'),
    mode              text        NOT NULL CHECK (mode IN ('test', 'live')),
    status            text        NOT NULL DEFAULT 'queued' CHECK (status IN
                          ('queued', 'pending', 'succeeded', 'declined', 'failed', 'failed_ambiguous', 'needs_review')),
    kashier_order_id  text,
    transaction_id    text,
    response_code     text        CHECK (char_length(response_code) <= 100),
    send_started_at   timestamptz,
    settled_at        timestamptz,
    settled_by        text        CHECK (settled_by IN ('system', 'ops')),
    created_at        timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT billing_charge_attempts_merchant_order_key UNIQUE (merchant_order_id),
    CONSTRAINT billing_charge_attempts_period_fk FOREIGN KEY (period_id, tenant_id)
        REFERENCES billing_periods (id, tenant_id),
    -- first / renewal always pay a period; only proration and card verification may stand alone.
    CONSTRAINT billing_charge_attempts_period_shape CHECK (kind IN ('proration', 'card_verify') OR period_id IS NOT NULL),
    CONSTRAINT billing_charge_attempts_settled_shape CHECK ((settled_at IS NULL) = (settled_by IS NULL))
);
CREATE UNIQUE INDEX billing_charge_attempts_one_in_flight
    ON billing_charge_attempts (period_id) WHERE status IN ('pending', 'failed_ambiguous', 'needs_review');
CREATE UNIQUE INDEX billing_charge_attempts_one_succeeded
    ON billing_charge_attempts (period_id) WHERE status = 'succeeded';
CREATE INDEX billing_charge_attempts_tenant_idx ON billing_charge_attempts (tenant_id, created_at);

-- ---- 7. billing_events — append-only ledger; corrections are new rows ----------------------------------------
-- details NEVER carries a token, key or card data.
CREATE TABLE billing_events (
    id              uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id       uuid        NOT NULL REFERENCES tenants(id),
    subscription_id uuid,
    type            text        NOT NULL CHECK (char_length(type) BETWEEN 1 AND 80),
    actor_type      text        NOT NULL CHECK (actor_type IN ('user', 'system', 'ops')),
    actor_id        uuid,
    reason          text        CHECK (char_length(reason) <= 500),
    details         jsonb       NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(details) = 'object'),
    created_at      timestamptz NOT NULL DEFAULT clock_timestamp(),
    CONSTRAINT billing_events_subscription_fk FOREIGN KEY (subscription_id, tenant_id)
        REFERENCES billing_subscriptions (id, tenant_id),
    CONSTRAINT billing_events_user_actor CHECK (actor_type <> 'user' OR actor_id IS NOT NULL)
);
CREATE INDEX billing_events_tenant_idx ON billing_events (tenant_id, created_at);

CREATE FUNCTION billing_events_append_only() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'billing_events is append-only (% refused); a correction is a new row', TG_OP;
END $$;
CREATE TRIGGER billing_events_append_only BEFORE UPDATE OR DELETE ON billing_events
    FOR EACH ROW EXECUTE FUNCTION billing_events_append_only();
CREATE TRIGGER billing_events_no_truncate BEFORE TRUNCATE ON billing_events
    FOR EACH STATEMENT EXECUTE FUNCTION billing_events_append_only();

-- ---- 8. billing_trial_claims — one trial per Shopify shop, across all tenants --------------------------------
-- The primary key is global: RLS hides other tenants' rows, but the unique index still refuses a second tenant.
CREATE TABLE billing_trial_claims (
    shop_domain text        PRIMARY KEY CHECK (shop_domain ~ '^[a-z0-9][a-z0-9-]*\.myshopify\.com$'),
    tenant_id   uuid        NOT NULL REFERENCES tenants(id),
    claimed_at  timestamptz NOT NULL DEFAULT now()
);

-- ---- RLS (NULLIF pattern) on every tenant table ---------------------------------------------------------------
DO $$
DECLARE t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['billing_customers', 'billing_payment_methods', 'billing_subscriptions',
                             'billing_periods', 'billing_charge_attempts', 'billing_events', 'billing_trial_claims']
    LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format($p$CREATE POLICY tenant_isolation ON %I
            USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
            WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)$p$, t);
    END LOOP;
END $$;

-- ---- app_user privileges --------------------------------------------------------------------------------------
REVOKE UPDATE, DELETE, TRUNCATE ON billing_customers       FROM app_user;  -- the reference is permanent
REVOKE DELETE, TRUNCATE         ON billing_payment_methods FROM app_user;  -- soft delete: status / deleted_at
REVOKE DELETE, TRUNCATE         ON billing_subscriptions   FROM app_user;  -- 'free' is the end state
REVOKE DELETE, TRUNCATE         ON billing_periods         FROM app_user;  -- 'void' instead
REVOKE DELETE, TRUNCATE         ON billing_charge_attempts FROM app_user;
REVOKE UPDATE, DELETE, TRUNCATE ON billing_events          FROM app_user;  -- append-only
REVOKE UPDATE, DELETE, TRUNCATE ON billing_trial_claims    FROM app_user;  -- a claim is forever

COMMENT ON COLUMN tenants.plan IS
    'DEPRECATED (V251): billing state lives in billing_subscriptions. Do not read or write for billing.';
