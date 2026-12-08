-- ============================================================
-- V290 — Returns → Shopify R4 (approved 2026-12-08): a portal / Lookup exchange's replacement exists in Shopify as
-- the return's EXCHANGE LINE and is put aside at the Traced Main location from submit until Traced ships it.
--
-- tenants.shopify_exchange_hold_enabled / _since — the per-tenant switch (default OFF). Only exchange requests
--   submitted (portal) / created (Lookup) at/after _since get a hold; everything else is exactly today's behaviour.
-- tenants.shopify_exchange_hold_release_days — "Release held exchange items if not approved within N days" (1–30,
--   default 3); NULL = "Keep them held until I act".
-- return_requests.shopify_exchange_hold — decided ONCE when the request is made (switch on + all three write scopes);
--   the hold flow and Traced's own "committed from submit" count follow this flag only.
-- return_requests.shopify_hold_released_at — the auto-release undid the hold while the request waited for approval;
--   approving it later creates a fresh return and holds again.
--
-- shopify_exchange_holds — one row per replacement unit per hold cycle (a cycle = one Shopify return; a release /
--   merge / add-item undoes the cycle and a later create starts the next). Written only by
--   portal.ShopifyExchangeHoldService. Holds the Shopify ids Traced needs to find its own exchange line again:
--   the ExchangeLineItem, the order LineItem it became, its fulfillment order (+ FO line, location), our hold,
--   the fulfillment Traced created; and the price Traced asked for. No PII.
--
-- shopify_return_actions gets the R4 actions (same claim-before-call states as process / close):
--   exchange_process  returnProcess of the return's exchange lines        unit_key 'x:<return gid>'
--   fo_move           fulfillmentOrderMove to the Traced Main location     unit_key 'fo:<fo gid>'
--   fo_hold           fulfillmentOrderHold (OTHER, traced-exchange)        unit_key 'fo:<fo gid>'
--   fo_release        fulfillmentOrderReleaseHold (ours + AWAITING_PAYMENT) unit_key 'fo:<fo gid>'
--   fulfil            fulfillmentCreate with the tracking number          unit_key 'fo:<fo gid>'
--   exchange_undo     refundCreate restockType CANCEL of the exchange line unit_key 'h:<hold row id>'
--   retired           a settled earlier cycle's process / remove / cancel / close row, kept for the record when
--                     a fresh Shopify return starts for the same request (re-approval after a release, merge,
--                     add item): unit_key '<old action>:<old unit_key>@<old return id>'. Read by nothing.
-- ============================================================

ALTER TABLE tenants
    ADD COLUMN shopify_exchange_hold_enabled      boolean     NOT NULL DEFAULT false,
    ADD COLUMN shopify_exchange_hold_since        timestamptz,
    ADD COLUMN shopify_exchange_hold_release_days integer     DEFAULT 3
        CONSTRAINT tenants_shopify_exchange_hold_release_days_check
        CHECK (shopify_exchange_hold_release_days BETWEEN 1 AND 30);

ALTER TABLE return_requests
    ADD COLUMN shopify_exchange_hold    boolean     NOT NULL DEFAULT false,
    ADD COLUMN shopify_hold_released_at timestamptz;

ALTER TABLE shopify_return_actions DROP CONSTRAINT shopify_return_actions_action_check;
ALTER TABLE shopify_return_actions ADD CONSTRAINT shopify_return_actions_action_check
    CHECK (action IN ('process', 'remove', 'cancel', 'close', 'refund',
                      'exchange_process', 'fo_move', 'fo_hold', 'fo_release', 'fulfil', 'exchange_undo',
                      'retired'));

CREATE TABLE shopify_exchange_holds (
    id                  uuid          PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id           uuid          NOT NULL REFERENCES tenants(id),
    request_id          uuid          NOT NULL REFERENCES return_requests(id),
    item_id             uuid          NOT NULL REFERENCES return_request_items(id),
    cycle               integer       NOT NULL CHECK (cycle >= 1),
    variant_id          uuid          NOT NULL REFERENCES variants(id),
    return_gid          text          NOT NULL,
    exchange_line_gid   text,
    order_line_gid      text,
    fo_gid              text,
    fo_line_gid         text,
    fo_location_gid     text,
    hold_gid            text,
    fulfillment_gid     text,
    tracking_number     text,
    expected_unit_price numeric(12,2),
    applied_discount    numeric(12,2) CHECK (applied_discount IS NULL OR applied_discount >= 0),
    price_status        text          CHECK (price_status IN ('matched', 'unmatched', 'mismatch')),
    state               text          NOT NULL DEFAULT 'created'
        CHECK (state IN ('created', 'held', 'hold_failed', 'fulfilled', 'fulfilled_in_shopify', 'fulfil_failed',
                         'undone', 'undo_failed')),
    state_reason        text,
    created_at          timestamptz   NOT NULL DEFAULT now(),
    updated_at          timestamptz   NOT NULL DEFAULT now(),
    held_at             timestamptz,
    fulfilled_at        timestamptz,
    undone_at           timestamptz,
    UNIQUE (tenant_id, request_id, cycle, item_id)
);
CREATE INDEX shopify_exchange_holds_request_idx ON shopify_exchange_holds (tenant_id, request_id);
CREATE INDEX shopify_exchange_holds_line_idx ON shopify_exchange_holds (tenant_id, order_line_gid)
    WHERE order_line_gid IS NOT NULL;
CREATE INDEX shopify_exchange_holds_open_idx ON shopify_exchange_holds (tenant_id, state)
    WHERE state IN ('created', 'held', 'hold_failed', 'fulfil_failed', 'undo_failed');

ALTER TABLE shopify_exchange_holds ENABLE ROW LEVEL SECURITY;
ALTER TABLE shopify_exchange_holds FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON shopify_exchange_holds
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);
GRANT SELECT, INSERT, UPDATE ON shopify_exchange_holds TO app_user;
REVOKE DELETE, TRUNCATE ON shopify_exchange_holds FROM app_user;
