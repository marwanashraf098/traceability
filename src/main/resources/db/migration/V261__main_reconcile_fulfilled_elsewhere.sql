-- Main reconcile: fulfilled_elsewhere_unshipped (2026-12-02). Units Shopify fulfilled at an opted-in non-Main location
-- (traced.main-reconcile.elsewhere-locations) that Traced still holds at Main or hasn't picked yet — subtracted from the
-- target (MainReconcileRules.EVALUATE_ELSEWHERE_SQL). Recorded on every diff and write next to fulfilled_unpicked.
-- Both tables already have RLS enabled + forced (V201 / V203); a constant default is a metadata-only change.
ALTER TABLE main_reconcile_diffs  ADD COLUMN fulfilled_elsewhere_unshipped integer NOT NULL DEFAULT 0;
ALTER TABLE main_reconcile_writes ADD COLUMN fulfilled_elsewhere_unshipped integer NOT NULL DEFAULT 0;
