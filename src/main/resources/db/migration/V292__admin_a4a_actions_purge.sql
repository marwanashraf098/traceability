-- V292 — Super admin A4a (ClickUp 123ru7v4fja): the action framework + the guided tenant purge.
-- Step 0 design approved 2026-12-08 (D1–D8). Escape hatch #20 = admin_purge_preview + admin_purge_execute.
--
--  1. admin_sessions.step_up_credential_id — which passkey made the latest step-up (checked by the hatch).
--  2. admin_action_runs — every registered admin action (kinds 'sign_out', 'purge'). RLS + FORCE, traced_admin only;
--     a guard trigger keeps traced_admin from ever writing 'executing' / 'done' (only the hatch does) and keeps the
--     identity columns immutable.
--  3. billing_trial_claim_tombstones — a purged tenant's trial claim survives as sha256(shop domain), no tenant link
--     (D5). app_user may SELECT (BillingTrials.claimShop); only the hatch inserts.
--  4. billing_events_append_only — DELETE allowed only while the transaction-local marker traced.purge_run names an
--     admin_action_runs row that is 'executing', kind 'purge', for the row's own tenant (D2). UPDATE / TRUNCATE and
--     any other DELETE are still refused, even for the owner.
--  5. ops_backup.tenant_purge_rows — the purge backup (one row per backed-up row, secrets left out), readable by the
--     owner only; rows older than 30 days are deleted by TenantPurgeBackupCleanupJob (D6).
--  6. Hatch #20: admin_purge_tables() (internal, the frozen delete order), admin_purge_preview(tenant, kind) and
--     admin_purge_execute(run, tenant, kind). SECURITY DEFINER, owned by the migrating BYPASSRLS role, search_path pinned,
--     EXECUTE for traced_admin only.

DO $$
BEGIN
    IF NOT (SELECT rolbypassrls OR rolsuper FROM pg_roles WHERE rolname = current_user) THEN
        RAISE EXCEPTION 'V292: hatch #20 must be owned by a BYPASSRLS role; % is not', current_user;
    END IF;
END $$;

-- ── 1. step-up credential ───────────────────────────────────────────────────────────────────────────────────────────
ALTER TABLE admin_sessions ADD COLUMN step_up_credential_id bytea;
GRANT UPDATE (step_up_credential_id) ON admin_sessions TO traced_admin;

-- ── 2. admin_action_runs ────────────────────────────────────────────────────────────────────────────────────────────
CREATE TABLE admin_action_runs (
    id                    uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    kind                  text NOT NULL CHECK (kind IN ('sign_out', 'purge')),
    tenant_id             uuid NOT NULL,          -- no FK: the run outlives the tenant it purged
    tenant_label          text NOT NULL CHECK (char_length(tenant_label) <= 200),
    params                jsonb NOT NULL DEFAULT '{}'::jsonb,
    status                text NOT NULL DEFAULT 'draft'
                          CHECK (status IN ('draft', 'confirmed', 'executing', 'done', 'failed', 'cancelled', 'expired')),
    created_by            uuid NOT NULL REFERENCES admin_users(id),
    created_at            timestamptz NOT NULL DEFAULT now(),
    dry_run               jsonb NOT NULL,
    dry_run_hash          text NOT NULL CHECK (dry_run_hash ~ '^[0-9a-f]{64}$'),
    confirmed_by          uuid REFERENCES admin_users(id),
    confirmed_at          timestamptz,
    confirm_session_id    uuid,
    confirm_credential_id bytea,
    executed_at           timestamptz,
    result                jsonb,
    error                 text CHECK (error IS NULL OR char_length(error) <= 200),
    ended_at              timestamptz,
    backup_deleted_at     timestamptz,
    notice_pending        boolean NOT NULL DEFAULT false,
    notice_since          timestamptz,
    notice_sent_to        uuid[] NOT NULL DEFAULT '{}',
    CHECK ((status = 'confirmed') <= (confirmed_at IS NOT NULL AND confirm_session_id IS NOT NULL
                                       AND confirm_credential_id IS NOT NULL AND confirmed_by IS NOT NULL)),
    CHECK ((status = 'done') = (executed_at IS NOT NULL)),
    CHECK ((status IN ('done', 'failed', 'cancelled', 'expired')) = (ended_at IS NOT NULL))
);
-- One live run per tenant at a time (a draft, a confirmed one, or one executing).
CREATE UNIQUE INDEX admin_action_runs_one_live_per_tenant
    ON admin_action_runs (tenant_id) WHERE status IN ('draft', 'confirmed', 'executing');
CREATE INDEX admin_action_runs_created_idx ON admin_action_runs (created_at DESC, id DESC);
CREATE INDEX admin_action_runs_tenant_idx ON admin_action_runs (tenant_id, created_at DESC);
CREATE INDEX admin_action_runs_notice_idx ON admin_action_runs (notice_since) WHERE notice_pending;

REVOKE ALL ON admin_action_runs FROM PUBLIC;
DO $$
DECLARE r text;
BEGIN
    FOREACH r IN ARRAY ARRAY['app_user', 'anon', 'authenticated', 'service_role'] LOOP
        IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = r) THEN
            EXECUTE format('REVOKE ALL ON admin_action_runs FROM %I', r);
        END IF;
    END LOOP;
END $$;
ALTER TABLE admin_action_runs ENABLE ROW LEVEL SECURITY;
ALTER TABLE admin_action_runs FORCE ROW LEVEL SECURITY;
GRANT SELECT, INSERT, UPDATE ON admin_action_runs TO traced_admin;
CREATE POLICY admin_only ON admin_action_runs FOR ALL TO traced_admin USING (true) WITH CHECK (true);

-- traced_admin writes drafts, confirms, cancels, expires, fails and the e-mail bookkeeping. Only the hatch (the owner)
-- moves a run to 'executing' / 'done' and writes executed_at / result; nobody changes what a run IS.
CREATE OR REPLACE FUNCTION admin_action_runs_guard() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF current_user = 'traced_admin' AND (NEW.status <> 'draft' OR NEW.executed_at IS NOT NULL
                OR NEW.result IS NOT NULL OR NEW.confirmed_at IS NOT NULL) THEN
            RAISE EXCEPTION 'admin_action_runs: a run starts as a draft' USING ERRCODE = 'check_violation';
        END IF;
        RETURN NEW;
    END IF;
    IF (NEW.id, NEW.kind, NEW.tenant_id, NEW.tenant_label, NEW.params, NEW.created_by, NEW.created_at, NEW.dry_run,
        NEW.dry_run_hash) IS DISTINCT FROM
       (OLD.id, OLD.kind, OLD.tenant_id, OLD.tenant_label, OLD.params, OLD.created_by, OLD.created_at, OLD.dry_run,
        OLD.dry_run_hash) THEN
        RAISE EXCEPTION 'admin_action_runs: what a run is never changes' USING ERRCODE = 'check_violation';
    END IF;
    IF current_user = 'traced_admin' THEN
        IF NEW.status IN ('executing', 'done') AND NEW.status IS DISTINCT FROM OLD.status THEN
            RAISE EXCEPTION 'admin_action_runs: only the purge hatch executes a run' USING ERRCODE = 'check_violation';
        END IF;
        IF (NEW.executed_at, NEW.result) IS DISTINCT FROM (OLD.executed_at, OLD.result) THEN
            RAISE EXCEPTION 'admin_action_runs: only the purge hatch records a result' USING ERRCODE = 'check_violation';
        END IF;
        IF OLD.status IN ('done', 'failed', 'cancelled', 'expired') AND NEW.status IS DISTINCT FROM OLD.status THEN
            RAISE EXCEPTION 'admin_action_runs: an ended run stays ended' USING ERRCODE = 'check_violation';
        END IF;
        IF NEW.status = 'confirmed' AND OLD.status <> 'confirmed' AND OLD.status <> 'draft' THEN
            RAISE EXCEPTION 'admin_action_runs: only a draft is confirmed' USING ERRCODE = 'check_violation';
        END IF;
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER admin_action_runs_guard BEFORE INSERT OR UPDATE ON admin_action_runs
    FOR EACH ROW EXECUTE FUNCTION admin_action_runs_guard();

-- ── 3. trial claim tombstones ───────────────────────────────────────────────────────────────────────────────────────
CREATE TABLE billing_trial_claim_tombstones (
    shop_hash        text PRIMARY KEY CHECK (shop_hash ~ '^[0-9a-f]{64}$'),   -- sha256 of the lowercase shop domain
    first_claimed_at timestamptz NOT NULL,
    tombstoned_at    timestamptz NOT NULL DEFAULT now()
);
REVOKE ALL ON billing_trial_claim_tombstones FROM PUBLIC;
DO $$
DECLARE r text;
BEGIN
    FOREACH r IN ARRAY ARRAY['anon', 'authenticated', 'traced_admin', 'service_role'] LOOP
        IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = r) THEN
            EXECUTE format('REVOKE ALL ON billing_trial_claim_tombstones FROM %I', r);
        END IF;
    END LOOP;
END $$;
ALTER TABLE billing_trial_claim_tombstones ENABLE ROW LEVEL SECURITY;
ALTER TABLE billing_trial_claim_tombstones FORCE ROW LEVEL SECURITY;
REVOKE ALL ON billing_trial_claim_tombstones FROM app_user;
GRANT SELECT ON billing_trial_claim_tombstones TO app_user;
CREATE POLICY tombstones_read ON billing_trial_claim_tombstones FOR SELECT TO app_user USING (true);

-- ── 4. billing_events: the purge's one way through ──────────────────────────────────────────────────────────────────
CREATE OR REPLACE FUNCTION billing_events_append_only() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    v_marker text := current_setting('traced.purge_run', true);
BEGIN
    IF TG_OP = 'DELETE' AND v_marker ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
       AND EXISTS (SELECT 1 FROM public.admin_action_runs r
                    WHERE r.id = v_marker::uuid AND r.status = 'executing' AND r.kind = 'purge'
                      AND r.tenant_id = OLD.tenant_id) THEN
        RETURN OLD;
    END IF;
    RAISE EXCEPTION 'billing_events is append-only (% refused); a correction is a new row', TG_OP;
END $$;

-- ── 5. purge backup ─────────────────────────────────────────────────────────────────────────────────────────────────
CREATE SCHEMA IF NOT EXISTS ops_backup;
REVOKE ALL ON SCHEMA ops_backup FROM PUBLIC;
DO $$
DECLARE r text;
BEGIN
    FOREACH r IN ARRAY ARRAY['app_user', 'anon', 'authenticated', 'traced_admin', 'service_role'] LOOP
        IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = r) THEN
            EXECUTE format('REVOKE ALL ON SCHEMA ops_backup FROM %I', r);
        END IF;
    END LOOP;
END $$;
CREATE TABLE ops_backup.tenant_purge_rows (
    id           bigserial PRIMARY KEY,
    run_id       uuid NOT NULL,
    tenant_id    uuid NOT NULL,
    table_name   text NOT NULL,
    row_data     jsonb NOT NULL,
    backed_up_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX tenant_purge_rows_run_idx ON ops_backup.tenant_purge_rows (run_id, table_name);
CREATE INDEX tenant_purge_rows_age_idx ON ops_backup.tenant_purge_rows (backed_up_at);
REVOKE ALL ON ops_backup.tenant_purge_rows FROM PUBLIC;
REVOKE ALL ON SEQUENCE ops_backup.tenant_purge_rows_id_seq FROM PUBLIC;
DO $$
DECLARE r text;
BEGIN
    FOREACH r IN ARRAY ARRAY['app_user', 'anon', 'authenticated', 'traced_admin', 'service_role'] LOOP
        IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = r) THEN
            EXECUTE format('REVOKE ALL ON ops_backup.tenant_purge_rows FROM %I', r);
            EXECUTE format('REVOKE ALL ON SEQUENCE ops_backup.tenant_purge_rows_id_seq FROM %I', r);
        END IF;
    END LOOP;
END $$;

-- admin_purge_execute(run, tenant, kind): the caller names the run, its tenant AND the kind it means to run;
-- any mismatch is refused.
-- ── 6. hatch #20 ────────────────────────────────────────────────────────────────────────────────────────────────────

-- The frozen delete order: children before parents (levels of the FK graph between tenant tables, 2026-12-08), then
-- shopify_pending_links and tenants (handled in admin_purge_execute). EVERY public table with a tenant_id column must
-- be here — the preview's 'coverage' check and AdminPurgeCoverageTest refuse otherwise. A migration that adds a tenant
-- table re-creates this function with the table in its place.
CREATE OR REPLACE FUNCTION admin_purge_tables() RETURNS text[] LANGUAGE sql IMMUTABLE AS $$
SELECT ARRAY[
  -- L0
  'admin_alert_state','admin_tenant_flags','admin_tenant_snapshot','allocations','analytics_inventory_sync',
  'analytics_settings','audit_log','bazar_day_closes','bazar_event_prices','bazar_event_product_numbers',
  'bazar_event_sellers','bazar_payments','bazar_sale_counters','bazar_seller_invites','billing_customers',
  'billing_events','billing_free_gates','billing_keep_choice_scans','billing_keep_choice_variants','billing_keep_piece_choices','billing_keep_selections','billing_limit_states','billing_notices','billing_receipts',
  'billing_trial_claims','billing_webhook_events','bin_counters','bin_events','blocklist','bosta_discovery_failures',
  'customer_data_requests','exception_notifications','exception_resolutions','exchange_items','generic_conflict_scans',
  'label_reprints','magic_link_tokens','main_reconcile_diffs','main_reconcile_part1_claims',
  'main_reconcile_variant_state','main_reconcile_writes','order_fulfillment_tracking','order_notes',
  'pack_print_batch_items','pack_print_job_parts','pack_session_orders','paid_plans_announcement_state',
  'password_reset_codes','pickup_shipments','piece_counters','piece_events','place_count_scans',
  'plan_hold_shopify_syncs','portal_fee_area_overrides','portal_fee_rules','portal_lookup_attempts',
  'put_away_session_pieces','receipt_factory_scans','receipt_lines','refresh_tokens','return_refunds',
  'return_request_amounts','return_request_events','return_request_photos','return_session_shipments',
  'scan_relay_events','shipment_status_history','shipment_tracking_changes','shopify_exchange_holds','shopify_exchange_shadow_lines',
  'shopify_fulfillment_orders','shopify_inventory_adjustments','shopify_oauth_state','shopify_return_actions',
  'shopify_return_intakes','shopify_rfo_dispositions','shopify_webhook_events','stock_take_expected',
  'stock_take_scans','stock_take_scope_variants','stock_take_shopify_syncs','stock_take_untagged_counts',
  'tenant_ad_attribution','tenant_courier_simulation','transfer_send_batch_items','transfer_shopify_syncs',
  'unlinked_bosta_deliveries','untracked_unit_piece_links','user_ui_state','variant_shopify_levels',
  -- L1
  'bazar_sales','billing_charge_attempts','billing_keep_runs','exchanges','label_codes','main_reconcile_runs',
  'pack_print_jobs','pickups','place_counts','portal_assets','put_away_sessions','return_session_items',
  'scan_pairings','shopify_exchange_lines','shopify_exchange_shadows','shopify_return_lines','stock_take_sessions',
  'untracked_unit_intakes','webhook_events',
  -- L2
  'bazar_receipts','billing_payment_methods','billing_periods','label_code_batches','label_run_lines',
  'pack_print_batches','pack_sessions','return_request_items','return_sessions','shopify_returns','transfer_pieces',
  -- L3
  'bazar_events','billing_subscriptions','order_items','pieces','return_requests','tag_sessions','transfer_lines',
  'transfer_send_batches',
  -- L4
  'bins','receipts','shipments','transfers','variants',
  -- L5
  'courier_accounts','label_runs','locations','orders','products',
  -- L6
  'stores',
  -- L7
  'users']::text[]
$$;

-- Tables with a tenant_id column that a purge KEEPS: the admin's own run history (it records the purge itself).
CREATE OR REPLACE FUNCTION admin_purge_kept_tables() RETURNS text[] LANGUAGE sql IMMUTABLE AS $$
SELECT ARRAY['admin_action_runs']::text[]
$$;

-- Columns never copied into the backup (credentials and secrets; a restore means reconnecting / resetting).
CREATE OR REPLACE FUNCTION admin_purge_secret_keys() RETURNS text[] LANGUAGE sql IMMUTABLE AS $$
SELECT ARRAY['access_token_encrypted','refresh_token_encrypted','api_secret_encrypted','client_id_encrypted',
             'webhook_secret','api_key_encrypted','key_auth_fail_key_hash','token_hash','code_hash',
             'device_secret_hash','pair_code_hash','password_hash','pin_code','card_token_encrypted',
             'agreement_id_encrypted','refund_details_encrypted','ip_hash']::text[]
$$;

-- Timestamps inside a preview are written in UTC whatever the session's TimeZone, so the dry run's hash never depends on
-- which connection computed it.
CREATE OR REPLACE FUNCTION admin_purge_ts(p timestamptz) RETURNS text LANGUAGE sql IMMUTABLE AS $$
SELECT to_char(p AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"')
$$;

-- Above this many rows a purge is refused in the panel ("use the manual script"). Set from the 2026-12-08 rehearsal
-- (REPORT-A4A.md); changing it is a migration.
CREATE OR REPLACE FUNCTION admin_purge_row_limit() RETURNS bigint LANGUAGE sql IMMUTABLE AS $$ SELECT 150000::bigint $$;

CREATE OR REPLACE FUNCTION admin_purge_preview(p_tenant uuid, p_kind text DEFAULT 'purge')
RETURNS jsonb
LANGUAGE plpgsql
STABLE
SECURITY DEFINER
SET search_path = pg_catalog, public
AS $$
DECLARE
    v_t           record;
    v_out         jsonb;
    v_checks      jsonb := '[]'::jsonb;
    v_tables      jsonb := '{}'::jsonb;
    v_list        text[] := public.admin_purge_tables();
    v_catalog     text[];
    v_missing     text[];
    v_extra       text[];
    v_name        text;
    v_n           bigint;
    v_bytes       bigint;
    v_total       bigint := 0;
    v_total_bytes bigint := 0;
    v_fk          record;
    v_cross       jsonb := '{}'::jsonb;
    v_cross_n     bigint := 0;
    v_sign_out    record;
    v_simulated   boolean;
    v_a bigint; v_b bigint; v_c bigint; v_d bigint; v_e bigint;
BEGIN
    IF p_kind NOT IN ('sign_out', 'purge') THEN
        RAISE EXCEPTION 'A4A_WRONG_KIND' USING ERRCODE = 'P0001';
    END IF;
    SELECT id, name, created_at, is_demo INTO v_t FROM public.tenants WHERE id = p_tenant;
    IF NOT FOUND THEN
        RETURN jsonb_build_object('kind', p_kind, 'tenant', NULL, 'found', false);
    END IF;
    v_simulated := EXISTS (SELECT 1 FROM public.tenant_courier_simulation WHERE tenant_id = p_tenant);

    v_checks := v_checks || jsonb_build_object('key', 'tenant_allowed', 'ok', NOT v_t.is_demo AND NOT v_simulated,
        'count', (v_t.is_demo)::int + (v_simulated)::int);

    IF p_kind = 'sign_out' THEN
        SELECT count(*) FILTER (WHERE active) INTO v_a FROM public.users WHERE tenant_id = p_tenant;
        SELECT count(*) INTO v_b FROM public.refresh_tokens WHERE tenant_id = p_tenant AND revoked_at IS NULL;
        SELECT count(*) INTO v_c FROM public.scan_pairings WHERE tenant_id = p_tenant AND revoked_at IS NULL;
        SELECT count(*) INTO v_d FROM public.courier_accounts WHERE tenant_id = p_tenant AND status = 'active';
        RETURN jsonb_build_object(
            'kind', 'sign_out', 'found', true,
            'tenant', jsonb_build_object('id', v_t.id, 'name', v_t.name, 'created_at', public.admin_purge_ts(v_t.created_at)),
            'checks', v_checks,
            'counts', jsonb_build_object('active_users', v_a, 'live_sessions', v_b, 'live_phone_pairings', v_c,
                                         'active_courier_accounts', v_d));
    END IF;

    -- Coverage: the frozen list must be exactly the catalog's tenant tables.
    SELECT array_agg(c.relname::text ORDER BY c.relname) INTO v_catalog
      FROM pg_catalog.pg_class c JOIN pg_catalog.pg_attribute a
        ON a.attrelid = c.oid AND a.attname = 'tenant_id' AND NOT a.attisdropped
     WHERE c.relnamespace = 'public'::regnamespace AND c.relkind IN ('r', 'p')
       AND NOT c.relname::text = ANY (public.admin_purge_kept_tables());
    SELECT array_agg(x ORDER BY x) INTO v_missing FROM unnest(v_catalog) x WHERE NOT x = ANY (v_list);
    SELECT array_agg(x ORDER BY x) INTO v_extra FROM unnest(v_list) x WHERE NOT x = ANY (v_catalog);
    v_checks := v_checks || jsonb_build_object('key', 'coverage', 'ok', v_missing IS NULL AND v_extra IS NULL,
        'count', COALESCE(cardinality(v_missing), 0) + COALESCE(cardinality(v_extra), 0));

    -- Rows + estimated size per table (only tables that hold rows of this tenant are listed).
    FOREACH v_name IN ARRAY v_list LOOP
        IF NOT v_name = ANY (v_catalog) THEN CONTINUE; END IF;
        EXECUTE format('SELECT count(*), COALESCE(sum(pg_column_size(x.*)), 0) FROM public.%I x WHERE x.tenant_id = $1',
                       v_name) INTO v_n, v_bytes USING p_tenant;
        IF v_n > 0 THEN v_tables := v_tables || jsonb_build_object(v_name, v_n); END IF;
        v_total := v_total + v_n;
        v_total_bytes := v_total_bytes + v_bytes;
    END LOOP;
    SELECT count(*) INTO v_n FROM public.shopify_pending_links WHERE consumed_by_tenant = p_tenant;
    IF v_n > 0 THEN v_tables := v_tables || jsonb_build_object('shopify_pending_links', v_n); END IF;
    v_total := v_total + v_n + 1;   -- + the tenants row

    -- 1. Signed out (D4): a done sign-out run at least 30 minutes old, and still nobody can get in.
    SELECT id, executed_at INTO v_sign_out FROM public.admin_action_runs
     WHERE tenant_id = p_tenant AND kind = 'sign_out' AND status = 'done'
     ORDER BY executed_at DESC LIMIT 1;
    SELECT count(*) FILTER (WHERE active) INTO v_a FROM public.users WHERE tenant_id = p_tenant;
    SELECT count(*) INTO v_b FROM public.refresh_tokens WHERE tenant_id = p_tenant AND revoked_at IS NULL;
    SELECT count(*) INTO v_c FROM public.scan_pairings WHERE tenant_id = p_tenant AND revoked_at IS NULL;
    SELECT count(*) INTO v_d FROM public.courier_accounts WHERE tenant_id = p_tenant AND status = 'active';
    v_checks := v_checks || jsonb_build_object('key', 'signed_out',
        'ok', v_sign_out.id IS NOT NULL AND v_sign_out.executed_at <= now() - interval '30 minutes'
              AND v_a + v_b + v_c + v_d = 0,
        'count', v_a + v_b + v_c + v_d);

    -- 2. Shopify app uninstalled (D8): every store row disconnected, never paused; a row disconnected before V266 (no
    --    reason) passes only when its shop sent no webhook for 7 days. A tenant that never connected passes.
    SELECT count(*) INTO v_n FROM public.stores s
     WHERE s.tenant_id = p_tenant
       AND (s.status <> 'disconnected'
            OR s.disconnect_reason = 'user_pause'
            OR (s.disconnect_reason IS NULL AND EXISTS (
                    SELECT 1 FROM public.shopify_webhook_events w
                     WHERE w.tenant_id = p_tenant AND w.shop_domain = s.shop_domain
                       AND w.received_at > now() - interval '7 days')));
    v_checks := v_checks || jsonb_build_object('key', 'shopify_uninstalled', 'ok', v_n = 0, 'count', v_n);

    -- 3. No courier work in flight.
    SELECT count(*) INTO v_a FROM public.shipments
     WHERE tenant_id = p_tenant AND internal_state IN ('with_courier', 'returning', 'exception');
    SELECT count(*) INTO v_b FROM public.return_requests
     WHERE tenant_id = p_tenant AND (booking_status IN ('pending', 'failed_ambiguous') OR status = 'pickup_booked');
    SELECT count(*) INTO v_c FROM public.pickups
     WHERE tenant_id = p_tenant AND closed_at IS NULL AND scheduled_date >= current_date;
    v_checks := v_checks || jsonb_build_object('key', 'no_courier_work', 'ok', v_a + v_b + v_c = 0,
        'count', v_a + v_b + v_c);

    -- 4. Billing settled: nothing active or in flight, every card's token deleted at Kashier.
    SELECT count(*) INTO v_a FROM public.billing_subscriptions
     WHERE tenant_id = p_tenant AND state IN ('active', 'past_due');
    SELECT count(*) INTO v_b FROM public.billing_charge_attempts
     WHERE tenant_id = p_tenant AND status IN ('queued', 'pending', 'failed_ambiguous', 'needs_review');
    SELECT count(*) INTO v_c FROM public.billing_payment_methods
     WHERE tenant_id = p_tenant AND (status <> 'deleted' OR kashier_token_deleted_at IS NULL);
    SELECT (SELECT count(*) FROM public.billing_receipts WHERE tenant_id = p_tenant AND send_status = 'sending')
         + (SELECT count(*) FROM public.billing_notices WHERE tenant_id = p_tenant AND send_status = 'sending')
      INTO v_d;
    v_checks := v_checks || jsonb_build_object('key', 'billing_settled', 'ok', v_a + v_b + v_c + v_d = 0,
        'count', v_a + v_b + v_c + v_d);

    -- 5. Never paid (D3): no succeeded charge of any kind, no receipt, no paid period — ever.
    SELECT (SELECT count(*) FROM public.billing_charge_attempts WHERE tenant_id = p_tenant AND status = 'succeeded')
         + (SELECT count(*) FROM public.billing_receipts WHERE tenant_id = p_tenant)
         + (SELECT count(*) FROM public.billing_periods WHERE tenant_id = p_tenant AND status = 'paid')
      INTO v_n;
    v_checks := v_checks || jsonb_build_object('key', 'never_paid', 'ok', v_n = 0, 'count', v_n);

    -- 6. Nothing open: bazar, sessions, transfers, pieces away on a transfer.
    SELECT (SELECT count(*) FROM public.bazar_events WHERE tenant_id = p_tenant AND status = 'live')
         + (SELECT count(*) FROM public.pack_sessions WHERE tenant_id = p_tenant AND status = 'open')
         + (SELECT count(*) FROM public.pickups WHERE tenant_id = p_tenant AND session_status = 'open')
         + (SELECT count(*) FROM public.return_sessions WHERE tenant_id = p_tenant AND status = 'open')
         + (SELECT count(*) FROM public.stock_take_sessions WHERE tenant_id = p_tenant AND status = 'open')
         + (SELECT count(*) FROM public.put_away_sessions WHERE tenant_id = p_tenant AND status = 'open')
         + (SELECT count(*) FROM public.place_counts WHERE tenant_id = p_tenant AND status = 'open')
         + (SELECT count(*) FROM public.label_runs WHERE tenant_id = p_tenant AND status = 'open')
         + (SELECT count(*) FROM public.tag_sessions WHERE tenant_id = p_tenant AND ended_at IS NULL)
         + (SELECT count(*) FROM public.transfers WHERE tenant_id = p_tenant AND status NOT IN ('closed', 'cancelled'))
         + (SELECT count(*) FROM public.pieces WHERE tenant_id = p_tenant AND status = 'out_on_transfer')
      INTO v_n;
    v_checks := v_checks || jsonb_build_object('key', 'nothing_open', 'ok', v_n = 0, 'count', v_n);

    -- 7. Inbound queues drained: webhooks processed, no live background job naming the tenant.
    SELECT (SELECT count(*) FROM public.shopify_webhook_events
             WHERE tenant_id = p_tenant AND processed_at IS NULL AND superseded_at IS NULL)
         + (SELECT count(*) FROM public.webhook_events WHERE tenant_id = p_tenant AND status = 'pending')
      INTO v_a;
    v_b := 0;
    IF to_regclass('public.jobrunr_jobs') IS NOT NULL THEN
        EXECUTE $q$SELECT count(*) FROM public.jobrunr_jobs
                    WHERE state IN ('AWAITING', 'SCHEDULED', 'ENQUEUED', 'PROCESSING') AND jobasjson LIKE $1$q$
           INTO v_b USING '%' || p_tenant::text || '%';
    END IF;
    v_checks := v_checks || jsonb_build_object('key', 'queues_drained', 'ok', v_a + v_b = 0, 'count', v_a + v_b);

    -- 8. Outbound Shopify stock writes settled (nothing pending with a token that may still work).
    SELECT (SELECT count(*) FROM public.shopify_inventory_adjustments WHERE tenant_id = p_tenant AND status = 'pending')
         + (SELECT count(*) FROM public.transfer_shopify_syncs WHERE tenant_id = p_tenant AND status = 'pending')
         + (SELECT count(*) FROM public.stock_take_shopify_syncs WHERE tenant_id = p_tenant AND status = 'pending')
         + (SELECT count(*) FROM public.plan_hold_shopify_syncs WHERE tenant_id = p_tenant AND status = 'pending')
      INTO v_n;
    v_checks := v_checks || jsonb_build_object('key', 'shopify_writes_settled', 'ok', v_n = 0, 'count', v_n);

    -- 9. No other tenant's row points at this tenant's rows (an FK without tenant_id can cross tenants).
    FOR v_fk IN
        SELECT co.conrelid::regclass::text AS child, co.confrelid::regclass::text AS parent, co.conname,
               (SELECT string_agg(format('p.%I = c.%I', pa.attname, ca.attname), ' AND ')
                  FROM unnest(co.conkey, co.confkey) k(ck, pk)
                  JOIN pg_catalog.pg_attribute ca ON ca.attrelid = co.conrelid AND ca.attnum = k.ck
                  JOIN pg_catalog.pg_attribute pa ON pa.attrelid = co.confrelid AND pa.attnum = k.pk) AS jn
          FROM pg_catalog.pg_constraint co
         WHERE co.contype = 'f' AND co.connamespace = 'public'::regnamespace
           AND co.conrelid::regclass::text = ANY (v_catalog) AND co.confrelid::regclass::text = ANY (v_catalog)
           AND NOT EXISTS (SELECT 1 FROM unnest(co.conkey) k
                             JOIN pg_catalog.pg_attribute a ON a.attrelid = co.conrelid AND a.attnum = k
                            WHERE a.attname = 'tenant_id')
         ORDER BY 1, 3
    LOOP
        EXECUTE format('SELECT count(*) FROM public.%s c JOIN public.%s p ON %s
                         WHERE p.tenant_id = $1 AND c.tenant_id IS DISTINCT FROM $1', v_fk.child, v_fk.parent, v_fk.jn)
           INTO v_n USING p_tenant;
        IF v_n > 0 THEN
            v_cross := v_cross || jsonb_build_object(v_fk.child || '→' || v_fk.parent, v_n);
            v_cross_n := v_cross_n + v_n;
        END IF;
    END LOOP;
    v_checks := v_checks || jsonb_build_object('key', 'no_cross_tenant_links', 'ok', v_cross_n = 0, 'count', v_cross_n);

    -- 10. Size: within what the panel may purge in one transaction (D7).
    v_checks := v_checks || jsonb_build_object('key', 'within_size_limit', 'ok', v_total <= public.admin_purge_row_limit(),
        'count', v_total);

    SELECT count(*) INTO v_n FROM public.billing_trial_claims WHERE tenant_id = p_tenant;
    v_out := jsonb_build_object(
        'kind', 'purge', 'found', true,
        'tenant', jsonb_build_object('id', v_t.id, 'name', v_t.name, 'created_at', public.admin_purge_ts(v_t.created_at)),
        'checks', v_checks,
        'tables', v_tables,
        'total_rows', v_total,
        'backup_bytes_estimate', v_total_bytes,
        'row_limit', public.admin_purge_row_limit(),
        'cross_tenant_links', v_cross,
        'signed_out_at', public.admin_purge_ts(v_sign_out.executed_at),
        'trial_claims', v_n,
        'stores', (SELECT COALESCE(jsonb_agg(jsonb_build_object('shop_domain', s.shop_domain, 'status', s.status,
                                                                'reason', s.disconnect_reason) ORDER BY s.shop_domain), '[]')
                     FROM public.stores s WHERE s.tenant_id = p_tenant),
        'courier_accounts', (SELECT count(*) FROM public.courier_accounts WHERE tenant_id = p_tenant));
    RETURN v_out;
END $$;

CREATE OR REPLACE FUNCTION admin_purge_execute(p_run uuid, p_tenant uuid, p_kind text)
RETURNS jsonb
LANGUAGE plpgsql
VOLATILE
SECURITY DEFINER
SET search_path = pg_catalog, public
AS $$
DECLARE
    r          record;
    v_preview  jsonb;
    v_hash     text;
    v_check    jsonb;
    v_result   jsonb;
    v_counts   jsonb := '{}'::jsonb;
    v_list     text[] := public.admin_purge_tables();
    v_secret   text[] := public.admin_purge_secret_keys();
    v_name     text;
    v_backed   bigint;
    v_deleted  bigint;
    v_total    bigint := 0;
    v_left     jsonb := '{}'::jsonb;
    v_n        bigint;
    v_a bigint; v_b bigint; v_c bigint; v_d bigint;
    v_tomb     bigint := 0;
    v_t0       timestamptz := clock_timestamp();
BEGIN
    -- D1: bounded waits. The caller sets the statement timeout before the call (a timeout set inside a function does
    -- not re-arm the running statement's timer); this one covers anything the function runs after it.
    PERFORM set_config('lock_timeout', '5s', true);
    PERFORM set_config('statement_timeout', '600s', true);

    SELECT * INTO r FROM public.admin_action_runs WHERE id = p_run FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION 'A4A_RUN_NOT_FOUND' USING ERRCODE = 'P0001'; END IF;
    IF r.tenant_id IS DISTINCT FROM p_tenant THEN RAISE EXCEPTION 'A4A_WRONG_TENANT' USING ERRCODE = 'P0001'; END IF;
    IF r.kind IS DISTINCT FROM p_kind THEN RAISE EXCEPTION 'A4A_WRONG_KIND' USING ERRCODE = 'P0001'; END IF;
    IF r.status <> 'confirmed' OR r.executed_at IS NOT NULL THEN
        RAISE EXCEPTION 'A4A_RUN_NOT_CONFIRMED' USING ERRCODE = 'P0001';
    END IF;
    IF r.confirmed_at < now() - interval '10 minutes' THEN
        RAISE EXCEPTION 'A4A_RUN_EXPIRED' USING ERRCODE = 'P0001';
    END IF;
    -- The passkey step-up, from the session row itself (never trusted from the caller).
    IF NOT EXISTS (
        SELECT 1 FROM public.admin_sessions s
          JOIN public.admin_users u ON u.id = s.admin_user_id
          JOIN public.admin_webauthn_credentials w ON w.admin_user_id = u.id AND w.credential_id = s.step_up_credential_id
         WHERE s.id = r.confirm_session_id AND s.admin_user_id = r.confirmed_by
           AND s.stage = 'full' AND s.revoked_at IS NULL AND s.absolute_expires_at > now()
           AND s.step_up_at >= now() - interval '5 minutes'
           AND s.step_up_credential_id = r.confirm_credential_id
           AND u.disabled_at IS NULL AND w.removed_at IS NULL) THEN
        RAISE EXCEPTION 'A4A_STEP_UP_REQUIRED' USING ERRCODE = 'P0001';
    END IF;

    -- The fence: every insert into a tenant table takes FOR KEY SHARE on this row through its FK.
    PERFORM 1 FROM public.tenants WHERE id = p_tenant FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION 'A4A_TENANT_NOT_FOUND' USING ERRCODE = 'P0001'; END IF;

    v_preview := public.admin_purge_preview(p_tenant, r.kind);
    v_hash := encode(sha256(convert_to(v_preview::text, 'UTF8')), 'hex');
    IF v_hash <> r.dry_run_hash THEN RAISE EXCEPTION 'A4A_DRY_RUN_CHANGED' USING ERRCODE = 'P0001'; END IF;
    FOR v_check IN SELECT * FROM jsonb_array_elements(v_preview -> 'checks') LOOP
        IF NOT (v_check ->> 'ok')::boolean THEN
            RAISE EXCEPTION 'A4A_RELEASE_CHECK_FAILED:%', v_check ->> 'key' USING ERRCODE = 'P0001';
        END IF;
    END LOOP;

    UPDATE public.admin_action_runs SET status = 'executing' WHERE id = p_run;

    IF r.kind = 'sign_out' THEN
        UPDATE public.refresh_tokens SET revoked_at = now(), revoked_reason = 'logout_all'
         WHERE tenant_id = p_tenant AND revoked_at IS NULL;
        GET DIAGNOSTICS v_a = ROW_COUNT;
        UPDATE public.scan_pairings SET revoked_at = now(), revoked_reason = 'signed_out'
         WHERE tenant_id = p_tenant AND revoked_at IS NULL;
        GET DIAGNOSTICS v_b = ROW_COUNT;
        UPDATE public.users SET active = false WHERE tenant_id = p_tenant AND active;
        GET DIAGNOSTICS v_c = ROW_COUNT;
        UPDATE public.courier_accounts SET status = 'disconnected' WHERE tenant_id = p_tenant AND status = 'active';
        GET DIAGNOSTICS v_d = ROW_COUNT;
        v_result := jsonb_build_object('sessions_revoked', v_a, 'phone_pairings_revoked', v_b,
            'users_deactivated', v_c, 'courier_accounts_disconnected', v_d,
            'elapsed_ms', floor(extract(epoch FROM clock_timestamp() - v_t0) * 1000));
    ELSE
        -- D2: the one way through billing_events' append-only guard, valid only while this run is 'executing'.
        PERFORM set_config('traced.purge_run', p_run::text, true);

        -- D5: the trial claim survives as a hash of the shop domain, unless the founder released it.
        IF NOT COALESCE((r.params ->> 'release_trial_claim')::boolean, false) THEN
            INSERT INTO public.billing_trial_claim_tombstones (shop_hash, first_claimed_at)
            SELECT encode(sha256(convert_to(lower(c.shop_domain), 'UTF8')), 'hex'), c.claimed_at
              FROM public.billing_trial_claims c WHERE c.tenant_id = p_tenant
            ON CONFLICT (shop_hash) DO NOTHING;
            GET DIAGNOSTICS v_tomb = ROW_COUNT;
        END IF;

        -- Backup first (everything, before any row changes), then delete children before parents.
        FOREACH v_name IN ARRAY v_list LOOP
            EXECUTE format('INSERT INTO ops_backup.tenant_purge_rows (run_id, tenant_id, table_name, row_data)
                            SELECT $1, $2, %L, to_jsonb(x) - $3 FROM public.%I x WHERE x.tenant_id = $2', v_name, v_name)
              USING p_run, p_tenant, v_secret;
            GET DIAGNOSTICS v_backed = ROW_COUNT;
            v_counts := v_counts || jsonb_build_object(v_name, jsonb_build_array(v_backed, NULL));
        END LOOP;
        INSERT INTO ops_backup.tenant_purge_rows (run_id, tenant_id, table_name, row_data)
        SELECT p_run, p_tenant, 'shopify_pending_links', to_jsonb(x) - v_secret
          FROM public.shopify_pending_links x WHERE x.consumed_by_tenant = p_tenant;
        INSERT INTO ops_backup.tenant_purge_rows (run_id, tenant_id, table_name, row_data)
        SELECT p_run, p_tenant, 'tenants', to_jsonb(x) - v_secret FROM public.tenants x WHERE x.id = p_tenant;

        -- tenants.portal_logo_asset_id points INTO portal_assets: cleared first (the backup above keeps it).
        UPDATE public.tenants SET portal_logo_asset_id = NULL WHERE id = p_tenant AND portal_logo_asset_id IS NOT NULL;

        FOREACH v_name IN ARRAY v_list LOOP
            EXECUTE format('DELETE FROM public.%I WHERE tenant_id = $1', v_name) USING p_tenant;
            GET DIAGNOSTICS v_deleted = ROW_COUNT;
            v_backed := (v_counts -> v_name ->> 0)::bigint;
            IF v_deleted <> v_backed THEN
                RAISE EXCEPTION 'A4A_COUNT_MISMATCH:%', v_name USING ERRCODE = 'P0001';
            END IF;
            v_counts := jsonb_set(v_counts, ARRAY[v_name], to_jsonb(v_deleted));
            v_total := v_total + v_deleted;
        END LOOP;
        DELETE FROM public.shopify_pending_links WHERE consumed_by_tenant = p_tenant;
        GET DIAGNOSTICS v_deleted = ROW_COUNT;
        v_counts := v_counts || jsonb_build_object('shopify_pending_links', v_deleted);
        v_total := v_total + v_deleted;
        DELETE FROM public.tenants WHERE id = p_tenant;
        GET DIAGNOSTICS v_deleted = ROW_COUNT;
        IF v_deleted <> 1 THEN RAISE EXCEPTION 'A4A_COUNT_MISMATCH:tenants' USING ERRCODE = 'P0001'; END IF;
        v_total := v_total + 1;

        -- Verify: nothing of this tenant is left in any tenant table.
        FOREACH v_name IN ARRAY v_list LOOP
            EXECUTE format('SELECT count(*) FROM public.%I WHERE tenant_id = $1', v_name) INTO v_n USING p_tenant;
            IF v_n <> 0 THEN v_left := v_left || jsonb_build_object(v_name, v_n); END IF;
        END LOOP;
        IF v_left <> '{}'::jsonb
           OR EXISTS (SELECT 1 FROM public.tenants WHERE id = p_tenant)
           OR EXISTS (SELECT 1 FROM public.shopify_pending_links WHERE consumed_by_tenant = p_tenant) THEN
            RAISE EXCEPTION 'A4A_ROWS_LEFT' USING ERRCODE = 'P0001';
        END IF;
        SELECT count(*) INTO v_n FROM ops_backup.tenant_purge_rows WHERE run_id = p_run;
        PERFORM set_config('traced.purge_run', '', true);

        SELECT COALESCE(jsonb_object_agg(k, v), '{}'::jsonb) INTO v_counts
          FROM jsonb_each(v_counts) e(k, v) WHERE v <> '0'::jsonb;
        v_result := jsonb_build_object('deleted', v_counts, 'total_rows', v_total, 'backup_rows', v_n,
            'trial_claims_kept', v_tomb,
            'trial_claim_released', COALESCE((r.params ->> 'release_trial_claim')::boolean, false),
            'elapsed_ms', floor(extract(epoch FROM clock_timestamp() - v_t0) * 1000));
    END IF;

    UPDATE public.admin_action_runs
       SET status = 'done', executed_at = now(), ended_at = now(), result = v_result,
           notice_pending = true, notice_since = now(), notice_sent_to = '{}'
     WHERE id = p_run;
    RETURN v_result;
END $$;

REVOKE ALL ON FUNCTION admin_purge_tables() FROM PUBLIC;
REVOKE ALL ON FUNCTION admin_purge_secret_keys() FROM PUBLIC;
REVOKE ALL ON FUNCTION admin_purge_kept_tables() FROM PUBLIC;
REVOKE ALL ON FUNCTION admin_purge_row_limit() FROM PUBLIC;
REVOKE ALL ON FUNCTION admin_purge_ts(timestamptz) FROM PUBLIC;
REVOKE ALL ON FUNCTION admin_purge_preview(uuid, text) FROM PUBLIC;
REVOKE ALL ON FUNCTION admin_purge_execute(uuid, uuid, text) FROM PUBLIC;
REVOKE ALL ON FUNCTION admin_action_runs_guard() FROM PUBLIC;
DO $$
DECLARE r text;
BEGIN
    FOREACH r IN ARRAY ARRAY['app_user', 'anon', 'authenticated', 'service_role'] LOOP
        IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = r) THEN
            EXECUTE format('REVOKE ALL ON FUNCTION admin_purge_preview(uuid, text) FROM %I', r);
            EXECUTE format('REVOKE ALL ON FUNCTION admin_purge_execute(uuid, uuid, text) FROM %I', r);
            EXECUTE format('REVOKE ALL ON FUNCTION admin_purge_tables() FROM %I', r);
        END IF;
    END LOOP;
END $$;
GRANT EXECUTE ON FUNCTION admin_purge_preview(uuid, text) TO traced_admin;
GRANT EXECUTE ON FUNCTION admin_purge_execute(uuid, uuid, text) TO traced_admin;
