-- V266 (disconnect reason) — READ-ONLY. Run in psql as postgres (owner) BEFORE deploying V266:
-- lists exactly the stores the migration's backfill would mark 'app_uninstalled' (expected 2026-12-03:
-- j90uuk-yz only), and every other disconnected store with the evidence that keeps it a pause.
-- Same predicate as V266's backfill — change both together. Nothing here writes: it runs in a READ ONLY
-- transaction (Postgres refuses any write in it) and ends with ROLLBACK. Works before V266 (it reads no V266 column)
-- and after it.
BEGIN TRANSACTION READ ONLY;
SET LOCAL statement_timeout = '60s';

WITH last_uninstall AS (
    SELECT DISTINCT ON (e.tenant_id, e.shop_domain)
           e.tenant_id, e.shop_domain, e.received_at
    FROM shopify_webhook_events e
    WHERE e.topic = 'app/uninstalled'
      AND e.processed_at IS NOT NULL AND e.process_error IS NULL AND e.superseded_at IS NULL
    ORDER BY e.tenant_id, e.shop_domain, e.received_at DESC
)
SELECT s.shop_domain, s.connection_type, u.received_at AS last_uninstall_at, s.last_sync_at, s.oauth_upgraded_at,
       (SELECT max(later.received_at) FROM shopify_webhook_events later
         WHERE later.tenant_id = s.tenant_id AND later.shop_domain = s.shop_domain
           AND later.received_at > u.received_at
           AND later.topic NOT IN ('app/uninstalled', 'shop/redact', 'customers/redact', 'customers/data_request'))
           AS business_event_after_uninstall,
       (s.connection_type = 'oauth' AND u.received_at IS NOT NULL
        AND (s.last_sync_at IS NULL OR s.last_sync_at <= u.received_at)
        AND (s.oauth_upgraded_at IS NULL OR s.oauth_upgraded_at <= u.received_at)
        AND NOT EXISTS (
            SELECT 1 FROM shopify_webhook_events later
            WHERE later.tenant_id = s.tenant_id AND later.shop_domain = s.shop_domain
              AND later.received_at > u.received_at
              AND later.topic NOT IN ('app/uninstalled', 'shop/redact', 'customers/redact', 'customers/data_request')))
           AS backfill_marks_uninstalled
FROM stores s
LEFT JOIN last_uninstall u ON u.tenant_id = s.tenant_id AND u.shop_domain = s.shop_domain
WHERE s.status = 'disconnected'
ORDER BY backfill_marks_uninstalled DESC, s.shop_domain;

ROLLBACK;
