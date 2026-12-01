-- =============================================================================================
-- 2026-12-01 — damaged pieces whose Lookup "Condition" still says good (B1 decision 7).
--
-- pieces.condition (V81) is display metadata for Lookup; pieces.status is the truth. Every path into
-- 'damaged' sets condition = 'damaged' EXCEPT, before feat/transfer-damaged, the transfer condemned paths
-- (reconcile scan-back "condemned" and the shortfall's "condemned, not returned") — prod had 61 such pieces
-- (Nuvira 54, storm-eg 3, marwan 2, Traced Demo Store 2 on 2026-12-01). Deploy feat/transfer-damaged
-- FIRST (so no new ones appear), then run this.
--
-- Writes ONLY pieces.condition, ONLY on rows with status = 'damaged' AND condition = 'good'. No status
-- change, no piece_events row, no Shopify call, no other table. Re-running finds nothing to do.
--
-- psql as the database owner. Dry run by default (counts per tenant, then ROLLBACK):
--   psql "<conn>" -v ON_ERROR_STOP=1 -f scripts/ops/2026-12-01-damaged-condition-repair.sql
-- Apply (the same counts, the UPDATE, the counts after, COMMIT):
--   psql "<conn>" -v ON_ERROR_STOP=1 -v apply=yes -f scripts/ops/2026-12-01-damaged-condition-repair.sql
-- =============================================================================================

\set ON_ERROR_STOP on
\if :{?apply}
\else
\set apply no
\endif

BEGIN;

\echo '== Damaged pieces whose condition says good, per tenant (before) =='
SELECT t.name AS tenant, p.tenant_id, COUNT(*) AS pieces
FROM pieces p JOIN tenants t ON t.id = p.tenant_id
WHERE p.status = 'damaged' AND p.condition = 'good'
GROUP BY t.name, p.tenant_id
ORDER BY t.name;

SELECT COUNT(*) AS total_to_fix FROM pieces WHERE status = 'damaged' AND condition = 'good';

UPDATE pieces SET condition = 'damaged' WHERE status = 'damaged' AND condition = 'good';

\echo '== After the UPDATE (inside this transaction): rows still damaged + good — must be 0 =='
SELECT COUNT(*) AS remaining FROM pieces WHERE status = 'damaged' AND condition = 'good';

SELECT (:'apply' = 'yes') AS applying \gset
\if :applying
\echo '== apply=yes: COMMIT =='
COMMIT;
\else
\echo '== Dry run: ROLLBACK (nothing changed). Re-run with -v apply=yes to apply. =='
ROLLBACK;
\endif
