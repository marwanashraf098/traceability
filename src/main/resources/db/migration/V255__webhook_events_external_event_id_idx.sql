-- V255 — DB perf follow-ups (ClickUp 123ru7v3m73, 2026-12-01). Codifies the index hand-made on prod for the Bosta
-- dedupe (BostaWebhookJob step 4: EXISTS … WHERE external_event_id = ? AND status = 'processed' …). The dedupe is
-- deliberately cross-source (poll and webhook paths store the same idem key under different sources), so it can't
-- use webhook_events_idem (source, external_event_id) — this index is what keeps it ~1 ms.
--
-- Exact prod definition, IF NOT EXISTS and NO DROP first: prod already has this index (VALID, same definition), so
-- on prod this is a no-op — a DROP + CREATE (the V175 / V241 pattern) would rebuild a live 60 MB index for nothing.
-- IF NOT EXISTS checks the name only; WebhookPerfIndexesTest asserts the index exists AND is valid.
-- Non-transactional (.conf): CREATE INDEX CONCURRENTLY; one statement per file.
CREATE INDEX CONCURRENTLY IF NOT EXISTS webhook_events_external_event_id_idx
    ON public.webhook_events (external_event_id)
    WHERE external_event_id IS NOT NULL;
