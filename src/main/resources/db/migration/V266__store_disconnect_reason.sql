-- ============================================================
-- V266 — Why a store is disconnected: the owner's pause vs Shopify's app/uninstalled
-- (App Store review, requirements 2.3.1 / 2.3.4, 2026-12-03).
--
-- Before V266 the owner's Disconnect button (ShopifyDisconnectService) and the app/uninstalled
-- webhook (ShopifyWebhookProcessorJob) wrote the same status = 'disconnected'. The embedded
-- app's token exchange refuses every disconnected row (Disconnect = pause), so a merchant who
-- uninstalled and reinstalled from the App Store got the pause card and had to reconnect in
-- Traced. Now:
--   disconnect_reason  'user_pause'      — the owner's Disconnect button.
--                      'app_uninstalled' — Shopify's app/uninstalled; the next embedded open
--                                          (a reinstall) relinks it through token exchange.
--                      NULL              — read as a pause (the safe default): every row
--                                          disconnected before V266 that the backfill below
--                                          can't prove was uninstalled, and the seeders'
--                                          placeholder rows.
--   disconnected_at    when it was disconnected (NULL for rows disconnected before V266,
--                      except the backfilled ones).
--   reconnected_at     the last time a disconnected row was linked again (token exchange or
--                      an OAuth relink). An app/uninstalled event that happened before it
--                      (Triggered-At, else received_at) is stale (a late delivery of the uninstall the reinstall already
--                      answered) and is skipped; shop/redact for such a shop is skipped too.
--
-- A reason only ever sits on a disconnected row (CHECK + the trigger below, which clears it for
-- any writer that sets the status back).
-- ============================================================

-- When Shopify says the event happened (X-Shopify-Triggered-At, captured on every webhook from V266 on;
-- NULL for older rows or when the header is missing / unreadable). A Shopify RETRY keeps the original
-- Triggered-At but gets a new received_at, so the late-uninstall guard compares the event's time,
-- LEAST(COALESCE(triggered_at, received_at), received_at) — never later than its arrival.
ALTER TABLE shopify_webhook_events
    ADD COLUMN triggered_at timestamptz NULL;

COMMENT ON COLUMN shopify_webhook_events.triggered_at IS
    'X-Shopify-Triggered-At as sent (NULL = not sent / unreadable / before V266). Event time = LEAST(COALESCE(triggered_at, received_at), received_at).';

ALTER TABLE stores
    ADD COLUMN disconnect_reason text        NULL,
    ADD COLUMN disconnected_at   timestamptz NULL,
    ADD COLUMN reconnected_at    timestamptz NULL;

ALTER TABLE stores
    ADD CONSTRAINT stores_disconnect_reason_check
        CHECK (disconnect_reason IS NULL OR disconnect_reason IN ('user_pause', 'app_uninstalled')),
    ADD CONSTRAINT stores_disconnect_reason_only_when_disconnected
        CHECK (disconnect_reason IS NULL OR status = 'disconnected');

-- Every writer keeps the invariant, even one that only sets status (the upgrade_custom_app_to_oauth
-- hatch, ops scripts, fixtures): a row that is not disconnected never keeps a reason, and a row
-- that leaves 'disconnected' is stamped reconnected_at (when the writer didn't set it). Runs before
-- the CHECKs. INVOKER, not a hatch.
CREATE FUNCTION stores_disconnect_reason_sync() RETURNS trigger
    LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.status IS DISTINCT FROM 'disconnected' THEN
        NEW.disconnect_reason := NULL;
        NEW.disconnected_at   := NULL;
        IF TG_OP = 'UPDATE' AND OLD.status = 'disconnected'
           AND NEW.reconnected_at IS NOT DISTINCT FROM OLD.reconnected_at THEN
            NEW.reconnected_at := now();
        END IF;
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER stores_disconnect_reason_sync
    BEFORE INSERT OR UPDATE OF status, disconnect_reason, disconnected_at ON stores
    FOR EACH ROW EXECUTE FUNCTION stores_disconnect_reason_sync();

COMMENT ON COLUMN stores.disconnect_reason IS
    'V266: user_pause (Disconnect button) | app_uninstalled (Shopify webhook; the next embedded open relinks) | '
    'NULL = read as a pause. Only on a disconnected row.';
COMMENT ON COLUMN stores.disconnected_at IS 'V266: when the row was disconnected (NULL before V266 unless backfilled).';
COMMENT ON COLUMN stores.reconnected_at IS
    'V266: last relink of a disconnected row. app/uninstalled / shop/redact events received before it are stale.';

-- ── Backfill: only what we can prove ─────────────────────────────────────────────────────
-- A disconnected OAuth row is marked 'app_uninstalled' only when its latest app/uninstalled
-- event (processed, not superseded, no error) is the last thing we can see happen to it:
--   - no other Shopify event of that shop (compliance topics excepted: customers/* and
--     shop/redact arrive after an uninstall by design) received after it — Shopify deletes a
--     shop's subscriptions on uninstall, so a later business event means it was reconnected;
--   - no import (last_sync_at) and no OAuth upgrade after it.
-- The Disconnect button left no trace before V266, so a button pause after a reconnect is
-- covered by the "nothing after the uninstall" rule. Everything else stays NULL (= pause).
-- Expected on prod 2026-12-03: one shop (j90uuk-yz). Check before deploying:
-- scripts/ops/2026-12-03-disconnect-reason-backfill-check.sql.
WITH last_uninstall AS (
    SELECT DISTINCT ON (e.tenant_id, e.shop_domain)
           e.tenant_id, e.shop_domain, e.received_at
    FROM shopify_webhook_events e
    WHERE e.topic = 'app/uninstalled'
      AND e.processed_at IS NOT NULL AND e.process_error IS NULL AND e.superseded_at IS NULL
    ORDER BY e.tenant_id, e.shop_domain, e.received_at DESC
), proven AS (
    SELECT s.id, u.received_at
    FROM stores s
    JOIN last_uninstall u ON u.tenant_id = s.tenant_id AND u.shop_domain = s.shop_domain
    WHERE s.status = 'disconnected'
      AND s.connection_type = 'oauth'
      AND (s.last_sync_at IS NULL OR s.last_sync_at <= u.received_at)
      AND (s.oauth_upgraded_at IS NULL OR s.oauth_upgraded_at <= u.received_at)
      AND NOT EXISTS (
          SELECT 1 FROM shopify_webhook_events later
          WHERE later.tenant_id = s.tenant_id AND later.shop_domain = s.shop_domain
            AND later.received_at > u.received_at
            AND later.topic NOT IN ('app/uninstalled', 'shop/redact', 'customers/redact', 'customers/data_request'))
)
UPDATE stores s
   SET disconnect_reason = 'app_uninstalled',
       disconnected_at   = p.received_at
  FROM proven p
 WHERE s.id = p.id;

DO $$
DECLARE shops text;
BEGIN
    SELECT string_agg(shop_domain, ', ' ORDER BY shop_domain) INTO shops
    FROM stores WHERE disconnect_reason = 'app_uninstalled';
    RAISE NOTICE 'V266 backfill: app_uninstalled = [%]', COALESCE(shops, '');
END $$;
