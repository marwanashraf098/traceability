-- Deleted Shopify variants, Part B (2026-12-10).
--
-- A variant is marked deleted in Shopify only after a GraphQL nodes(ids:) read returned null for it — never from a
-- payload alone — and the mark is cleared when a later read returns the node again. The ONE writer of these columns is
-- catalog.VariantDeletion. Marking is metadata only: no piece moves, no Shopify write.
--   shopify_deleted_at          when Traced confirmed the deletion (NULL = live, or never checked)
--   shopify_deleted_source      which signal led to the confirming read: webhook (products/update without the
--                               variant), products_delete, import (the catalog import no longer returns it),
--                               push_error (a stock update failed "product was deleted"), backfill (one-off)
--   shopify_deleted_checked_at  the last nodes(ids:) read for this variant, either answer (throttles re-checks)
-- shopify_inventory_adjustments.failure_class gains 'variant_deleted': a failed claim on a variant confirmed deleted —
-- never retried automatically, and it raises only the shopify_variant_deleted alert (not the generic sync-failed ones).

ALTER TABLE variants
    ADD COLUMN shopify_deleted_at         timestamptz NULL,
    ADD COLUMN shopify_deleted_source     text        NULL
        CHECK (shopify_deleted_source IN ('webhook', 'products_delete', 'import', 'push_error', 'backfill')),
    ADD COLUMN shopify_deleted_checked_at timestamptz NULL,
    ADD CONSTRAINT variants_shopify_deleted_source_pair
        CHECK ((shopify_deleted_at IS NULL) = (shopify_deleted_source IS NULL));

CREATE INDEX variants_shopify_deleted_idx ON variants (tenant_id) WHERE shopify_deleted_at IS NOT NULL;

ALTER TABLE shopify_inventory_adjustments DROP CONSTRAINT shopify_inventory_adjustments_failure_class_check;
ALTER TABLE shopify_inventory_adjustments ADD CONSTRAINT shopify_inventory_adjustments_failure_class_check
    CHECK (failure_class IN ('never_sent', 'rejected', 'ambiguous', 'variant_deleted'));
