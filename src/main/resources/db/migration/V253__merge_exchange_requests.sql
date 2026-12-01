-- V253 — Merge exchange requests S1 / S2 (ClickUp 123ru7v3ptb / 123ru7v3ptc, approved by Marawan 2026-12-01).
--
-- 1. A request merged into another one is closed with close_reason 'merged' and names the request it was merged into
--    (return_requests.merged_into_request_id, same tenant — composite FK on the new (id, tenant_id) key). The two go
--    together (CHECK), and a request is never merged into itself. RequestMerge is the only writer of the column.
-- 2. Merging (and the portal's "add another item") recomputes the survivor's frozen amounts while it is still
--    'requested' — the V210 trigger still refuses any UPDATE after that. app_user may now also UPDATE item_value and
--    the single-item paid price columns (cleared once a request holds more than one item, as PortalAmounts.freeze
--    already does at submit).
-- No new table: nothing new under RLS. Nothing else changes.

ALTER TABLE return_requests DROP CONSTRAINT return_requests_close_reason_check;
ALTER TABLE return_requests
    ADD CONSTRAINT return_requests_close_reason_check
        CHECK (close_reason IN ('no_refund', 'rest_not_coming', 'other', 'exchange_failed', 'nothing_owed', 'merged'));

ALTER TABLE return_requests ADD CONSTRAINT return_requests_id_tenant_key UNIQUE (id, tenant_id);

ALTER TABLE return_requests
    ADD COLUMN merged_into_request_id uuid,
    ADD CONSTRAINT return_requests_merged_into_fk
        FOREIGN KEY (merged_into_request_id, tenant_id) REFERENCES return_requests (id, tenant_id),
    ADD CONSTRAINT return_requests_merged_shape
        CHECK ((merged_into_request_id IS NOT NULL) = (close_reason IS NOT DISTINCT FROM 'merged')),
    ADD CONSTRAINT return_requests_merged_not_self
        CHECK (merged_into_request_id IS NULL OR merged_into_request_id <> id);

CREATE INDEX return_requests_merged_into_idx ON return_requests (tenant_id, merged_into_request_id)
    WHERE merged_into_request_id IS NOT NULL;

GRANT UPDATE (item_value, original_unit_price, original_price_source) ON return_request_amounts TO app_user;
