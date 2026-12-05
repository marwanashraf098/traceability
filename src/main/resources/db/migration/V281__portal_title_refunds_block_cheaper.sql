-- V281 — Returns portal: an editable title, "Allow returns" (exchange-only portal) and "When the new item costs less"
-- (ClickUp 123ru7v3z61, 2026-12-05). Every default is today's behaviour for every existing tenant.
--
-- 1. tenants.portal_refunds_enabled — "Allow returns (refunds)". OFF: the portal is exchange-only — no new refund
--    request, no refund quote, no "refund if out of stock" fallback (stored false). Requests already open are never
--    touched. At least one of returns / exchanges stays on (PortalSettingsService.update, on the final state after the
--    booking cascade → 409 RETURNS_NEEDS_EXCHANGES). Written only by PortalSettingsService.update.
-- 2. tenants.portal_title_en / portal_title_ar — the portal's step-1 heading per language; NULL = the default copy of
--    that language ("Start a return", or "Start an exchange" while returns are off). Plain text, ≤ 60 characters,
--    no line breaks or control characters (checked in Java → 400 TITLE_FORMAT; the length is also a CHECK here).
-- 3. tenants.portal_exchange_block_cheaper — "When the new item costs less: Don't allow". Fees rollout only (same
--    gating as "When the new item costs more"); written only by CustomerFeeSettingsService.putExchangePricing
--    (audited). ON: an exchange whose raw price difference, both sides rounded to whole EGP, is below 0 is refused
--    (PortalAmounts.exchangeBlock 'cheaper', ExchangeCatalogue filter). Free same-product swaps and defect
--    replacements are exempt; an unknown paid price is never blocked.
--
-- tenants keeps its existing RLS policy and V1's table grants (app_user may UPDATE every column) — no new policy,
-- grant or hatch. No orders column, so no merchant_orders / warehouse_orders re-create. Metadata-only ADD COLUMNs.
ALTER TABLE tenants ADD COLUMN portal_refunds_enabled boolean NOT NULL DEFAULT true;
ALTER TABLE tenants ADD COLUMN portal_title_en text NULL;
ALTER TABLE tenants ADD COLUMN portal_title_ar text NULL;
ALTER TABLE tenants ADD CONSTRAINT tenants_portal_title_en_length CHECK (char_length(portal_title_en) <= 60);
ALTER TABLE tenants ADD CONSTRAINT tenants_portal_title_ar_length CHECK (char_length(portal_title_ar) <= 60);
ALTER TABLE tenants ADD COLUMN portal_exchange_block_cheaper boolean NOT NULL DEFAULT false;
