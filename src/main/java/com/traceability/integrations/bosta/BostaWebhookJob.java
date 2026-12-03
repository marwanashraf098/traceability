package com.traceability.integrations.bosta;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.inventory.*;
import com.traceability.security.EncryptionService;
import com.traceability.tenancy.TenantContext;
import org.jobrunr.jobs.annotations.Job;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

/**
 * Processes a persisted Bosta webhook event.
 *
 * Idempotency boundaries (two layers):
 *   1. Dedup check (optimization): if another row already has external_event_id=idemKey
 *      and status='processed', this row is a redelivery — mark as duplicate and return.
 *   2. State-machine guard (backstop): InventoryLedger.transition() rejects re-applying
 *      the same state. A crash after the ledger writes but before the final UPDATE leaves
 *      the event as 'pending' for retry; the re-run hits the already-applied fast-path
 *      (current==target) and skips cleanly. The external_event_id is set AFTER all state
 *      changes are applied.
 *
 * Verify-by-fetch: the webhook payload is an untrusted hint. We always re-fetch the
 * delivery from Bosta and act on the FETCHED state, not the payload state.
 *
 * Piece transition already-applied handling:
 *   Fast path — current == target: skip (no DB write).
 *   StateConflictException where getActual()==target: concurrent worker applied it first,
 *     treat as no-op.
 *   StateConflictException where getActual()!=target: piece in unexpected state, log warning,
 *     continue to next piece (do not fail the whole job).
 *   IllegalTransitionException: piece has no legal path to target (already terminal or in
 *     unrelated state machine branch), log warning and continue.
 *
 * Unlinked Mode-B deliveries: if no shipment row exists for the tracking_number, the
 * delivery is recorded in unlinked_bosta_deliveries for the operator to match manually,
 * and the webhook_event is marked processed (not failed — this is an expected Mode-B case).
 *
 * Failure modes:
 *   BostaTransientException (network/5xx) → rethrown → JobRunr retries
 *   BostaException (404 / permanent)      → webhook_events.status='failed'
 *   Mapped to exception shipment state    → webhook_events.status='failed' + alert
 */
@Component
public class BostaWebhookJob implements com.traceability.inventory.ExchangeLegAdvancer {

    private static final Logger log = LoggerFactory.getLogger(BostaWebhookJob.class);

    private final JdbcTemplate        jdbc;
    private final TransactionTemplate tx;
    // 2026-11-24 (BROEK): advanceAtCommit runs from an after-commit callback — a REQUIRED template there joins the
    // ALREADY-COMMITTED transaction, so TenantAwareConnection never sets app.current_tenant and on app_user RLS the
    // fresh-leg read found nothing (70 of 70 catch-up commits left at 'created'). Its own new transaction fixes that.
    private final TransactionTemplate txNew;
    private final BostaGateway         bostaGateway;
    private final BostaStateMapper     stateMapper;
    private final EncryptionService    encryptionService;
    private final ObjectMapper         mapper;
    private final InventoryLedger      ledger;
    private final com.traceability.inventory.ShipmentLinkService shipmentLinkService;
    private final com.traceability.inventory.NotTracedTagger notTracedTagger;
    private final com.traceability.inventory.ExchangeIngestService exchangeIngestService;
    private final ExchangeStateInterpreter exchangeStateInterpreter;
    private final MatcherVersionHolder matcherVersionHolder;
    private final com.traceability.inventory.ExchangeMatchService exchangeMatchService;
    private final com.traceability.inventory.ExchangeService exchangeService;
    private final com.traceability.inventory.ShopifyInventoryService shopifyInventory;
    private final PreConnectDeliveryFilter preConnectFilter;

    public BostaWebhookJob(JdbcTemplate jdbc,
                            PlatformTransactionManager txm,
                            BostaGateway bostaGateway,
                            BostaStateMapper stateMapper,
                            EncryptionService encryptionService,
                            ObjectMapper mapper,
                            InventoryLedger ledger,
                            com.traceability.inventory.ShipmentLinkService shipmentLinkService,
                            com.traceability.inventory.NotTracedTagger notTracedTagger,
                            com.traceability.inventory.ExchangeIngestService exchangeIngestService,
                            ExchangeStateInterpreter exchangeStateInterpreter,
                            MatcherVersionHolder matcherVersionHolder,
                            com.traceability.inventory.ExchangeMatchService exchangeMatchService,
                            com.traceability.inventory.ExchangeService exchangeService,
                            com.traceability.inventory.ShopifyInventoryService shopifyInventory,
                            PreConnectDeliveryFilter preConnectFilter) {
        this.jdbc                = jdbc;
        this.tx                  = new TransactionTemplate(txm);
        this.txNew               = new TransactionTemplate(txm);
        this.txNew.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.bostaGateway        = bostaGateway;
        this.stateMapper         = stateMapper;
        this.encryptionService   = encryptionService;
        this.mapper              = mapper;
        this.ledger              = ledger;
        this.shipmentLinkService = shipmentLinkService;
        this.notTracedTagger     = notTracedTagger;
        this.exchangeIngestService = exchangeIngestService;
        this.exchangeStateInterpreter = exchangeStateInterpreter;
        this.matcherVersionHolder = matcherVersionHolder;
        this.exchangeMatchService = exchangeMatchService;
        this.exchangeService = exchangeService;
        this.shopifyInventory = shopifyInventory;
        this.preConnectFilter = preConnectFilter;
    }

    // Rate limit → reschedule (2026-10-04, V135). Setter-injected so hand-built instances keep working.
    private org.jobrunr.scheduling.JobScheduler jobScheduler;
    private int  rateLimitMaxRetries      = 8;
    private long rateLimitMaxDelaySeconds = 1800;
    private long rateLimitJitterSeconds   = 60;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setJobScheduler(org.jobrunr.scheduling.JobScheduler jobScheduler) {
        this.jobScheduler = jobScheduler;
    }

    // 2026-11-05 (BROEK BRK-47264-EG): the instant old-waybill check and the re-link after a forward leg ends.
    // Setter-injected so hand-built instances keep their constructor (null → neither runs).
    // Lazy (ObjectProvider): ActiveForwardLegCheckJob → BostaDeletionService → BostaIngestionHelper → this.
    private org.springframework.beans.factory.ObjectProvider<ActiveForwardLegCheckJob> activeLegCheckProvider;
    private org.springframework.beans.factory.ObjectProvider<BostaRelink> relinkProvider;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setActiveLegCheck(org.springframework.beans.factory.ObjectProvider<ActiveForwardLegCheckJob> activeLegCheck,
                                  org.springframework.beans.factory.ObjectProvider<BostaRelink> relink) {
        this.activeLegCheckProvider = activeLegCheck;
        this.relinkProvider = relink;
    }

    @org.springframework.beans.factory.annotation.Autowired
    public void setRateLimitRetry(
            @org.springframework.beans.factory.annotation.Value("${bosta.webhook.rate-limit-max-retries:8}") int maxRetries,
            @org.springframework.beans.factory.annotation.Value("${bosta.webhook.rate-limit-max-delay-seconds:1800}") long maxDelaySeconds,
            @org.springframework.beans.factory.annotation.Value("${bosta.webhook.rate-limit-jitter-seconds:60}") long jitterSeconds) {
        this.rateLimitMaxRetries      = maxRetries;
        this.rateLimitMaxDelaySeconds = maxDelaySeconds;
        this.rateLimitJitterSeconds   = jitterSeconds;
    }

    /** Sources whose events Traced writes from its own v2 search walks. */
    static final java.util.Set<String> OWN_LIST_SOURCES = java.util.Set.of("bosta_poll_discovery", "bosta_poll");

    private BostaListItemCache listItemCache;

    /** V229: a tenant whose Bosta key is known bad gets no verify-by-fetch (the event is stored as 'skipped'). */
    private BostaKeyHealth keyHealth;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setKeyHealth(BostaKeyHealth keyHealth) { this.keyHealth = keyHealth; }

    /**
     * 2026-11-16: the parent order of a post-connect exchange / customer return pickup whose order predates the
     * connect, imported on demand from Shopify (PreConnectParentImport). Absent in hand-wired tests → never imported.
     */
    private com.traceability.portal.PreConnectParentImport parentImport;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setParentImport(com.traceability.portal.PreConnectParentImport parentImport) {
        this.parentImport = parentImport;
    }

    /**
     * The imported pre-connect parent of this kept 25 / 30 delivery, or null (not a pre-connect parent's trip,
     * no importer, Shopify miss / failure — the reason is logged by the importer; ingest goes on either way).
     * Called with NO transaction open: the importer reads Shopify.
     */
    java.util.UUID preConnectParent(java.util.UUID tenantId, String trackingNumber, BostaDelivery delivery) {
        if (parentImport == null) return null;
        if (!Boolean.TRUE.equals(tx.execute(s ->
                preConnectFilter.needsPreConnectParent(tenantId, trackingNumber, delivery)))) {
            return null;
        }
        try {
            return parentImport.importParent(tenantId, delivery.businessReference()).orderId();
        } catch (RuntimeException e) {
            log.warn("Tracking {}: pre-connect parent import failed ({}) — ingested without it",
                trackingNumber, e.getClass().getSimpleName());
            return null;
        }
    }

    /** Stored v0 fields never carried into a v2 list delivery (they describe the past, not now). */
    private static final java.util.Set<String> NOT_CARRIED_OVER =
        java.util.Set.of("exceptionCode", "exceptionReason", "exceptionDetails", BostaListItemCache.SHAPE_FIELD);

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setListItemCache(BostaListItemCache listItemCache) {
        this.listItemCache = listItemCache;
    }

    /**
     * The delivery from a fresh v2 search item, or null → fetch v0 as usual. Used only for forward
     * deliveries (SEND / RTO — exchanges, CRPs and the rest read fields only the v0 shape has), and only
     * when no new delivery attempt happened since Traced's stored copy (the attempt history and failure
     * reasons live in v0's attempts[], which the list item doesn't carry): same numberOfAttempts as the
     * stored raw, or none at all for a delivery Traced hasn't stored. Fields the list item lacks
     * (attempts, star, isDelayed, …) are carried over from the stored raw so nothing derived from them is
     * blanked. The result is marked v2-list ({@link BostaListItemCache#SHAPE_FIELD}).
     */
    BostaDelivery fromListItem(UUID tenantId, String trackingNumber, JsonNode item) {
        if (!(item instanceof com.fasterxml.jackson.databind.node.ObjectNode obj)) return null;
        BostaDelivery d = BostaDelivery.fromRaw(trackingNumber, obj);
        if (!com.traceability.inventory.ShipmentLinkService.FORWARD_LINKABLE_TYPE_CODES.contains(d.typeCode())) return null;
        String stored = tx.execute(s -> jdbc.query(
            "SELECT raw::text FROM shipments WHERE tenant_id = ? AND tracking_number = ? AND provider = 'bosta' AND raw IS NOT NULL",
            rs -> rs.next() ? rs.getString(1) : null, tenantId, trackingNumber));
        com.fasterxml.jackson.databind.node.ObjectNode merged = obj.deepCopy();
        int listAttempts = obj.path("numberOfAttempts").asInt(0);
        if (stored != null) {
            JsonNode s;
            try { s = mapper.readTree(stored); } catch (Exception e) { return null; }
            if (s.path("numberOfAttempts").asInt(0) != listAttempts) return null;   // a new attempt → v0
            // Carry over what the list item lacks — but never an old exception: v2 gives the current one
            // as state.lastExceptionCode, and a stale top-level exceptionCode would win over it.
            s.fields().forEachRemaining(f -> {
                if (!merged.has(f.getKey()) && !NOT_CARRIED_OVER.contains(f.getKey())) merged.set(f.getKey(), f.getValue());
            });
        } else if (listAttempts > 0) {
            return null;
        }
        BostaListItemCache.mark(merged);
        return BostaDelivery.fromRaw(trackingNumber, merged);
    }

    // ---- private row types -------------------------------------------------

    private record ShipmentRow(UUID id, UUID orderId) {}
    private record PieceRow(String id, String status) {}

    // ---- job ---------------------------------------------------------------

    @Job(name = "Bosta webhook — event %0")
    public void process(long webhookEventId, UUID tenantId) {
        TenantContext.runAs(tenantId, (Runnable) () -> {

            // 1. Load payload (pending); transactional so GUC is set and RLS applies.
            //    The source is read too: only a 'shopify_fulfillment' event (inserted solely by
            //    BostaFulfillmentLinkService, never by a Bosta-facing endpoint) may carry the
            //    order hint used in step 8.5.
            final String[] sourceHolder = new String[1];
            JsonNode payload = tx.execute(s -> jdbc.query(
                "SELECT payload, source::text AS source FROM webhook_events WHERE id = ? AND status = 'pending'",
                rs -> {
                    if (!rs.next()) return null;
                    sourceHolder[0] = rs.getString("source");
                    try { return mapper.readTree(rs.getString("payload")); }
                    catch (Exception e) { throw new RuntimeException(e); }
                }, webhookEventId));

            if (payload == null) {
                log.debug("Webhook event {} not found or already processed — skipping", webhookEventId);
                return;
            }

            // 2. Extract payload fields (Bosta §8 camelCase shape).
            String trackingNumber = payload.path("trackingNumber").asText();
            int    payloadState   = payload.path("state").asInt(-1);
            String timestamp      = payload.path("updatedAt").asText("unknown");

            // 3. Idempotency key: stable for a given (trackingNumber, payloadState, timestamp).
            //    Based on the PAYLOAD (not the fetched state) so it is stable for redeliveries.
            String idemKey = sha256(trackingNumber + ":" + payloadState + ":" + timestamp);

            // 4. Dedup check (version-aware): block if a prior processed event covers this idem key.
            //    Block when:
            //      (a) linked outcome (error IS NULL or NOT LIKE 'unlinked:%') — always block, any version
            //      (b) unlinked at CURRENT matcher version — already retried with this logic; block
            //    Allow retry when only unlinked outcomes with old/null version exist:
            //      matcher_version IS NULL → pre-V44 legacy row; NULL = ? evaluates to NULL (not true)
            //      matcher_version <> current → different deploy stamped this row; strict inequality,
            //        no lexical ordering, safe for Flyway version strings like "9" vs "44"
            //    MUST run inside tx.execute() so TenantAwareConnection fires the GUC — webhook_events
            //    has RLS; without the GUC the query always sees no rows, making dedup a no-op.
            boolean alreadyDone = Boolean.TRUE.equals(tx.execute(s ->
                jdbc.queryForObject(
                    "SELECT EXISTS (" +
                    "  SELECT 1 FROM webhook_events " +
                    "  WHERE external_event_id = ? AND status = 'processed'" +
                    "    AND (" +
                    "      error IS NULL OR error NOT LIKE 'unlinked:%' " +  // linked → always block
                    "      OR matcher_version = ?" +                         // unlinked at current → already retried; block
                    "    )" +                           // unlinked with NULL or different version: retry eligible → NOT matched
                    ")",
                    Boolean.class, idemKey, matcherVersionHolder.get())));
            if (alreadyDone) {
                markDuplicate(webhookEventId, "duplicate: already processed");
                return;
            }

            // 5. Load this tenant's Bosta API key (under tenant context / RLS).
            String[] accountInfo = tx.execute(s -> jdbc.query(
                "SELECT api_key_encrypted FROM courier_accounts " +
                "WHERE tenant_id = ? AND provider = 'bosta' AND status = 'active' LIMIT 1",
                rs -> rs.next() ? new String[]{rs.getString(1)} : null,
                tenantId));

            if (accountInfo == null) {
                markFailed(webhookEventId, "No active Bosta account for tenant");
                return;
            }

            String rawApiKey = encryptionService.decrypt(accountInfo[0]);

            // 6. Verify-by-fetch: payload is untrusted; always re-fetch authoritative state —
            //    except an event Traced itself wrote from a fresh v2 search item (discovery / status
            //    poll, 2026-10-04): that item came from an authenticated Bosta call moments ago, so
            //    the delivery is built from it (see fromListItem for when it still fetches).
            BostaDelivery fromList = null;
            if (listItemCache != null && OWN_LIST_SOURCES.contains(sourceHolder[0])) {
                JsonNode item = listItemCache.take(webhookEventId);
                if (item != null) fromList = fromListItem(tenantId, trackingNumber, item);
            }
            BostaDelivery delivery;
            if (fromList == null && keyHealth != null && keyHealth.knownBad(tenantId)) {
                // V229: Bosta refuses this tenant's key — stored, marked skipped, no Bosta call (no budget spent).
                markSkipped(webhookEventId, BostaKeyHealth.SKIP_REASON);
                return;
            }
            if (fromList != null) delivery = fromList;
            else try {
                delivery = bostaGateway.fetchDelivery(rawApiKey, trackingNumber);
                if (keyHealth != null) keyHealth.recordOk(tenantId);
            } catch (BostaTransientException e) {
                log.warn("Transient Bosta fetch error for tracking {} — will retry: {}",
                    trackingNumber, e.getMessage());
                throw e;
            } catch (BostaRateLimitException e) {
                // A rate limit (Bosta's 429, or the shared limiter refusing a wait over its max) is
                // never a failure: the event stays pending and runs again after the retry-after.
                // A failed event would keep its idem key and strand the delivery (2026-10-04, V135).
                rescheduleRateLimited(webhookEventId, tenantId, trackingNumber, e.getRetryAfterSeconds());
                return;
            } catch (BostaException e) {
                if (keyHealth != null) keyHealth.onException(tenantId, e);
                markFailed(webhookEventId, "Bosta fetch error: " + e.getMessage());
                return;
            }

            if (delivery == null) {
                markFailed(webhookEventId, "Delivery not found: " + trackingNumber);
                return;
            }

            // 6.2 — Pre-connect filter (2026-10-02): a delivery, CRP, exchange or RTO whose
            // reference resolves to no Traced order and which belongs to before the tenant
            // connected Shopify is ignored — no unlinked row, no exchanges row, no EXC- order.
            // Traced-booked legs and anything already a shipment are never ignored; tenants with
            // a NULL cutoff (Jumi) are never filtered. See PreConnectDeliveryFilter. The
            // 'ignored_pre_connect:' note is not 'unlinked:%', so step 4 dedups redeliveries.
            final BostaDelivery fetched = delivery;
            if (Boolean.TRUE.equals(tx.execute(s ->
                    preConnectFilter.shouldIgnore(tenantId, trackingNumber, fetched)))) {
                log.info("Webhook {}: tracking {} ignored — pre-connect (ref='{}')",
                    webhookEventId, trackingNumber, delivery.businessReference());
                markProcessed(webhookEventId, idemKey, "ignored_pre_connect: " + trackingNumber);
                return;
            }

            // 6.5 — FR-EXCHANGE: type.code=30 (EXCHANGE) deliveries are rerouted BEFORE
            // step 7's generic (state_code, type) mapper is ever consulted — not just
            // before step 8's shipment lookup. This is deliberately earlier than "before
            // the shipment lookup" because state 41 has no :ALL fallback (V43) and V74
            // deletes the 41:EXCHANGE seed row (Phase 0 finding: it wrongly maps the
            // OUTBOUND leg to 'returning'). If this branch ran after stateMapper.map(), an
            // exchange first observed at state 41 would hit unknownCode() and be marked
            // failed before ever reaching here.
            //
            // Phase 3/4 restructure (Step 0 §0c finding): Phase 1 rerouted EVERY type-30
            // webhook here unconditionally, forever — including after Phase 3/4 creates a
            // real forward `shipments` row at pack (§3.2/§3.4). Left unconditional, that
            // row would never be updated again by any webhook: internal_state would freeze
            // at 'created', custody-lock HOLD/RELEASE (FR-16) would never apply, and
            // shipment_status_history/piece transitions would never fire for an exchange.
            // So this now branches on shipment existence: no forward shipments row yet →
            // pre-mapping/pre-pack, keep the Phase 1 behavior (upsert exchanges.raw +
            // derive exchanges.status — see ExchangeIngestService). A forward shipments
            // row already exists → post-pack, run the per-leg interpreter and apply its
            // result through the SAME writer every normal delivery uses (applyMappedState) —
            // never createOrFindShipment/createOrFindReturnShipment again for this
            // tracking (0a: the row already exists, this only ever UPDATEs it).
            if (delivery.typeCode() == 30) {
                ShipmentRow existingForward = tx.execute(s -> jdbc.query(
                    "SELECT id, order_id FROM shipments " +
                    "WHERE tracking_number = ? AND provider = 'bosta' AND shipment_leg = 'forward'",
                    rs -> rs.next() ? new ShipmentRow(
                        rs.getObject("id", UUID.class),
                        rs.getObject("order_id", UUID.class)) : null,
                    trackingNumber));

                if (existingForward == null) {
                    // Step 5c: an exchange Traced booked from a return request never enters the
                    // dashboard lane's gates or guessers — the row is kept (linked when the
                    // request is known) and the booking attaches it. See findOwnExchange().
                    com.traceability.inventory.ExchangeService.OwnExchange own =
                        exchangeService.findOwnExchange(tenantId, trackingNumber, delivery.raw());
                    if (own != null) {
                        exchangeIngestService.upsertOwn(tenantId, trackingNumber, delivery, own.requestId());
                        markProcessed(webhookEventId, idemKey, "exchange_own: " + trackingNumber);
                        if (own.requestId() != null) {
                            try {
                                exchangeService.attachForRequest(tenantId, own.requestId(), trackingNumber);
                            } catch (RuntimeException e) {
                                // Left for the booking's own attach / the sweeper; never fails the webhook.
                                log.warn("Exchange {}: attach to its request deferred ({})", trackingNumber,
                                    e.getClass().getSimpleName());
                            }
                        }
                        return;
                    }
                    ExchangeIngestService.IngestOutcome outcome =
                        exchangeIngestService.upsertFromDelivery(tenantId, trackingNumber, delivery);
                    // 2026-11-16: a post-connect exchange of a pre-connect order — its parent is imported
                    // from Shopify and set as the original (never blocks: no parent → stays unmatched).
                    if (outcome == ExchangeIngestService.IngestOutcome.ROUTED
                            && exchangeMatchService.unmatched(tenantId, trackingNumber)) {
                        java.util.UUID parent = preConnectParent(tenantId, trackingNumber, delivery);
                        if (parent != null) exchangeMatchService.matchToPreConnectParent(tenantId, trackingNumber, parent);
                    }
                    switch (outcome) {
                        case ROUTED -> markProcessed(webhookEventId, idemKey, "exchange: " + trackingNumber);
                        case HELD ->
                            // Inbound leg (raw.returnSpecs) not populated yet — Bosta only fills it
                            // in once the courier reaches the doorstep (state 41+). Not a rejection:
                            // no exchanges row, no unlinked row. A later webhook for this tracking
                            // re-runs upsertFromDelivery() and re-evaluates from scratch (Step 2
                            // Part B — Step 1 diagnosis §2b).
                            markProcessed(webhookEventId, idemKey, "exchange_held: " + trackingNumber);
                        case MULTI_ITEM -> {
                            // itemsCount != 1 on a leg, CONFIRMED (first sighting) — the
                            // single-variant-per-leg schema can't represent it. Falls back to the
                            // pre-existing generic unmatched lane so it still raises an exception,
                            // just not exchange-shaped ("do not auto-handle" — FR-EXCHANGE v2 §2
                            // data trap).
                            recordUnlinked(tenantId, trackingNumber, delivery, webhookEventId,
                                "EXCHANGE_MULTI_ITEM");
                            markProcessed(webhookEventId, idemKey, "unlinked: " + trackingNumber);
                        }
                    }
                    // Build task ("outbound exchange variant: exact-match auto-commit"):
                    // tryAutoMap() runs BEFORE attemptMatch() — an EXACT-resolved exchange
                    // flips to 'mapped' right here, so attemptMatch() (gated on status=
                    // 'mapped', see its javadoc) can usefully act in this SAME webhook
                    // invocation instead of waiting for a later one. Cheap no-op otherwise
                    // (status still 'needs_mapping', or resolver returned RECS/NONE).
                    exchangeService.tryAutoMap(trackingNumber);
                    // Step 3 Part B: cheap no-op pre-Phase-2 (status is still 'needs_mapping' —
                    // ExchangeMatchService only acts once status='mapped', see its javadoc).
                    // Kept here for symmetry/future-proofing with the post-pack call below.
                    exchangeMatchService.attemptMatch(trackingNumber);
                    return;
                }

                // Post-pack: interpret per-leg state off the most-recently-completed
                // raw.timeline[] entry (never the generic raw.state.value, which is the same
                // label for the whole code-46 family — Step 1 diagnosis §2a; never the bare
                // code either — Trap B). FAIL-SAFE DEFAULT: an unrecognized value applies NO
                // transition, refreshes raw only, and is left for exchange_unmapped_state
                // (ExceptionService) to surface for manual review — never guessed.
                java.util.Optional<BostaStateMapper.MappedState> interpreted =
                    exchangeStateInterpreter.interpretForwardLeg(delivery.raw());

                if (interpreted.isPresent()) {
                    applyMappedState(webhookEventId, tenantId, delivery,
                        interpreted.get(), existingForward);
                    markProcessed(webhookEventId, idemKey, "exchange_forward: " + trackingNumber);
                } else if (exchangeStateInterpreter.isOnHold(delivery.raw())) {
                    // D4 (2026-12-02): Bosta holds the exchange's returned item (the merchant refused it). Known, never a
                    // transition: the leg keeps its state, no piece moves; raw + provider_state + last_synced_at follow
                    // Bosta (provider_state too, so the poll's "unchanged" guard stops re-queuing the same 105).
                    // ExceptionService raises exchange_return_refused from the stored raw.
                    final ShipmentRow forward = existingForward;
                    tx.execute(s -> {
                        jdbc.update(
                            "UPDATE shipments SET raw = ?::jsonb, provider_state = ?, last_synced_at = now() WHERE id = ?",
                            delivery.raw().toString(), delivery.stateCode(), forward.id());
                        ShipmentSettlement.apply(jdbc, forward.id(), delivery.raw());
                        return null;
                    });
                    log.info("Exchange tracking {} on hold at Bosta (returned item held) — no transition applied",
                        trackingNumber);
                    markProcessed(webhookEventId, idemKey, "exchange_on_hold: " + trackingNumber);
                } else {
                    final ShipmentRow forward = existingForward;
                    tx.execute(s -> {
                        jdbc.update(
                            "UPDATE shipments SET raw = ?::jsonb, last_synced_at = now() WHERE id = ?",
                            delivery.raw().toString(), forward.id());
                        ShipmentSettlement.apply(jdbc, forward.id(), delivery.raw());
                        return null;
                    });
                    log.warn("Exchange tracking {} at unrecognized state.value — no transition applied, " +
                        "flagged for review", trackingNumber);
                    // "unlinked:" prefix deliberately reused: it makes this outcome
                    // retry-eligible under the SAME matcher_version mechanism (step 4) —
                    // once a future deploy adds this value to the interpreter's vocabulary,
                    // the bumped matcher_version automatically earns this event one retry.
                    markProcessed(webhookEventId, idemKey,
                        "unlinked:exchange_unmapped_state: " + trackingNumber);
                }
                // Step 5c: a request-linked exchange row keeps Bosta's latest raw too (no-op for
                // dashboard-made rows).
                exchangeIngestService.refreshOwnRaw(tenantId, trackingNumber, delivery.raw());
                // Step 3 Part B: raw refreshed above either way — returnSpecs may have newly
                // populated on THIS webhook even though it hadn't before Phase 2 mapping.
                exchangeMatchService.attemptMatch(trackingNumber);
                return;
            }

            // 7. Map the FETCHED state (not the payload state).
            BostaStateMapper.MappedState mapped =
                stateMapper.map(delivery.stateCode(), delivery.type());

            if (mapped.unknownCode()) {
                log.warn("Unknown Bosta state code {} type '{}' for tracking {} — alerting",
                    delivery.stateCode(), delivery.type(), trackingNumber);
                markFailed(webhookEventId,
                    "Unknown state code: " + delivery.stateCode() + " type: " + delivery.type());
                return;
            }

            // 8. Find shipment by tracking_number under RLS.
            //    In Mode-B the shipment row is created when we ingest from Bosta's list API
            //    and match by businessReference / phone+COD. A webhook may arrive before that
            //    ingestion has run, so "no shipment found" is a normal case, not an error.
            ShipmentRow shipment = tx.execute(s -> jdbc.query(
                "SELECT id, order_id FROM shipments WHERE tracking_number = ? AND provider = 'bosta'",
                rs -> rs.next() ? new ShipmentRow(
                    rs.getObject("id", UUID.class),
                    rs.getObject("order_id", UUID.class)) : null,
                trackingNumber));

            if (shipment == null) {
                // 8.5 — Try to auto-match by businessReference / phone+COD (Mode B linking).
                //
                // MUST run inside tx.execute() so TenantAwareConnection fires the GUC before
                // matchByBusinessReference() queries orders. Without a transaction GUC='', RLS
                // filters every orders row, and even an exact string match returns NO_MATCH.
                // This is the 6th occurrence of the pattern — see TenantAwareConnection javadoc.
                // Fulfillment-driven link (2026-10-02): the order is already known — Shopify's
                // fulfillment on it carries this tracking number and the delivery's reference /
                // Shopify id were checked against it before this event was written.
                UUID hintedOrder = FULFILLMENT_SOURCE.equals(sourceHolder[0])
                    ? parseUuid(payload.path("orderId").asText(null)) : null;
                // V202: the leg this delivery replaces (a Shopify tracking edit) — same source rule as the order hint.
                UUID supersedes = hintedOrder != null ? parseUuid(payload.path("supersedes").asText(null)) : null;
                String supersedeKind = payload.path("supersedeKind").asText(null);
                // 2026-11-16: a customer return pickup created after the connect for a pre-connect order — its
                // parent is imported from Shopify first (no transaction open: a Shopify read), then the leg links
                // to it. No parent → the normal matchers below, unchanged.
                final UUID preConnectParent = hintedOrder == null && delivery.typeCode() == 25
                    ? preConnectParent(tenantId, trackingNumber, delivery) : null;
                ShipmentLinkService.LinkResult linkResult = tx.execute(s -> {
                    if (hintedOrder != null) {
                        return shipmentLinkService.linkDeliveryToOrder(tenantId, hintedOrder, trackingNumber, delivery,
                            mapped, supersedes, supersedeKind);
                    }
                    ShipmentLinkService.LinkResult parentLink = preConnectParent == null ? null
                        : shipmentLinkService.linkPreConnectReturnLeg(tenantId, preConnectParent, trackingNumber,
                            delivery, mapped);
                    return parentLink != null && parentLink.orderId() != null ? parentLink
                        : shipmentLinkService.tryMatchDelivery(tenantId, trackingNumber, delivery, mapped);
                });

                if (linkResult.orderId() != null) {
                    // Successfully matched — re-fetch shipment for steps 9–10.
                    shipment = tx.execute(s -> jdbc.query(
                        "SELECT id, order_id FROM shipments WHERE tracking_number = ? AND tenant_id = ? AND provider = 'bosta'",
                        rs -> rs.next() ? new ShipmentRow(
                            rs.getObject("id", UUID.class),
                            rs.getObject("order_id", UUID.class)) : null,
                        trackingNumber, tenantId));
                } else {
                    log.info("Webhook {}: tracking {} unmatched ({}) — recording as unlinked",
                        webhookEventId, trackingNumber, linkResult.unlinkedReason());
                    recordUnlinked(tenantId, trackingNumber, delivery, webhookEventId,
                                   linkResult.unlinkedReason());
                    markProcessed(webhookEventId, idemKey, "unlinked: " + trackingNumber);
                    // The order was found but still has a live Bosta forward leg: check that old waybill now.
                    ActiveForwardLegCheckJob activeLegCheck =
                        activeLegCheckProvider != null ? activeLegCheckProvider.getIfAvailable() : null;
                    if (ShipmentLinkService.REASON_ACTIVE_FORWARD_LEG.equals(linkResult.unlinkedReason())
                            && activeLegCheck != null) {
                        activeLegCheck.enqueue(tenantId, trackingNumber);
                    }
                    return;
                }
            }

            // Steps 9–10.5 (shipment state UPDATE, custody-lock HOLD/RELEASE, history row,
            // PII, piece transitions, not-traced tagging) live in applyMappedState() —
            // shared verbatim with the FR-EXCHANGE post-pack interpreter branch (step 6.5
            // above) so a normal delivery's write path and an exchange's post-pack write
            // path can never drift apart. See applyMappedState() javadoc.
            applyMappedState(webhookEventId, tenantId, delivery, mapped, shipment);

            // 11. Mark processed + claim external_event_id AFTER all state is applied.
            //     A crash before this step leaves the event 'pending' → retry-safe.
            try {
                tx.execute(s -> {
                    jdbc.update(
                        "UPDATE webhook_events " +
                        "SET status = 'processed', external_event_id = ?, processed_at = now() " +
                        "WHERE id = ?",
                        idemKey, webhookEventId);
                    return null;
                });
            } catch (DuplicateKeyException e) {
                // Concurrent worker claimed the same idemKey first.
                log.debug("Concurrent duplicate for webhook event {} — marking processed", webhookEventId);
                tx.execute(s -> {
                    jdbc.update(
                        "UPDATE webhook_events " +
                        "SET status = 'processed', processed_at = now(), error = 'concurrent duplicate' " +
                        "WHERE id = ?",
                        webhookEventId);
                    return null;
                });
            }
        });
    }

    /**
     * Steps 9–10.5: persist a resolved {@link BostaStateMapper.MappedState} onto an
     * existing forward shipment row — the shipment-state UPDATE (with the FR-16
     * custody-lock HOLD/RELEASE CASE), the shipment_status_history row, consignee PII
     * population, piece transitions, and not-traced tagging. Extracted verbatim from the
     * normal delivery flow (previously inline in {@link #process}) so the FR-EXCHANGE
     * Phase 3/4 post-pack interpreter branch (step 6.5) can reuse the exact same writer
     * instead of duplicating it — the two call sites must never drift apart, since this
     * is also where FR-16's custody guarantee and the never-received precondition
     * (returned_at) are written.
     *
     * Does NOT mark the webhook event processed — callers do that themselves (the normal
     * flow and the exchange flow use different {@code error} note conventions, so step 11
     * intentionally stays outside this shared method).
     */
    private void applyMappedState(Long webhookEventId, UUID tenantId, BostaDelivery delivery,
                                   BostaStateMapper.MappedState mapped, ShipmentRow resolvedShipment) {
        // V202 fence: a leg REPLACED by a Shopify tracking edit (BostaSupersede) only keeps Bosta's raw / state for
        // its old delivery — no history row, no piece move, no internal_state (so no unique-index error, no order
        // effect). Real movement of the old delivery raises HIGH superseded_waybill_moving.
        if (Boolean.TRUE.equals(tx.execute(s -> BostaSupersede.isReplaced(jdbc, resolvedShipment.id())))) {
            tx.execute(s -> { BostaSupersede.fence(jdbc, resolvedShipment.id(), delivery, mapped.shipmentInternalState()); return null; });
            log.info("Tracking {}: replaced leg {} — Bosta state {} stored only (fence)", delivery.trackingNumber(),
                resolvedShipment.id(), delivery.stateCode());
            return;
        }
        // webhookEventId is null for a manually-triggered application (the admin
        // re-interpret action — see reinterpretExchangeForwardLeg()): shipment_status_
        // history.webhook_event_id is a nullable FK (V40) precisely for this — a
        // non-webhook-triggered history row, not a fabricated one. Every real webhook
        // call site still passes its actual id (auto-boxed long → Long, unchanged).
        // 9. Persist updated courier state on the shipment row.
        //    For state 46/60 (returned), set returned_at to start the
        //    never-received detection clock (FR-12.4).
        //    For state 47 (exception), extract NDR code/reason from raw.
        boolean isReturnedState = "returned".equals(mapped.shipmentInternalState());
        Integer exceptionCode   = null;
        String  exceptionReason = null;
        if (mapped.isException() && delivery.raw() != null) {
            JsonNode raw = delivery.raw();
            JsonNode codeNode = raw.path("exceptionCode");
            // v2 list items carry no top-level exceptionCode: state.lastExceptionCode (2026-10-04).
            if (!codeNode.isNumber()) codeNode = raw.path("state").path("lastExceptionCode");
            if (codeNode.isNumber()) exceptionCode = codeNode.asInt();
            else if (codeNode.isTextual() && codeNode.asText().matches("\\d+")) exceptionCode = Integer.parseInt(codeNode.asText());
            exceptionReason = raw.path("exceptionReason").asText(null);
            if (exceptionReason == null || exceptionReason.isBlank()) {
                exceptionReason = raw.path("exceptionDetails").asText(null);
            }
            if (exceptionReason == null || exceptionReason.isBlank()) {
                JsonNode ex = raw.path("state").path("exception");
                if (ex.isArray() && ex.size() > 0) {
                    JsonNode lastEx = ex.get(ex.size() - 1);
                    exceptionReason = lastEx.path("reason").asText(lastEx.path("value").asText(null));
                }
            }
            if (exceptionCode != null) {
                log.info("Tracking {} exception: code={} reason={}",
                    delivery.trackingNumber(), exceptionCode, exceptionReason);
            }
        }
        final Integer fExceptionCode   = exceptionCode;
        final String  fExceptionReason = exceptionReason;
        final BostaAttentionExtractor.AttentionFields af =
            BostaAttentionExtractor.extract(delivery.raw());
        final UUID[] endedLegOrder = {null};   // a forward leg Bosta ended (48 / 49 / 104) → re-link after commit
        // D3 (2026-12-02): a delivered type-30 forward leg stays delivered — ExchangeDeliveredLeg is THE rule.
        final boolean[] frozen = {false};
        tx.execute(s -> {
            frozen[0] = ExchangeDeliveredLeg.isFrozen(jdbc, resolvedShipment.id(), delivery.typeCode());
            // Custody-lock guard (FR-16):
            //   - HOLD: shipment_leg='forward', custody_locked_by_scan=true, incoming='created'
            //     (Bosta pre-transit codes 10/11/20 arriving after physical handover)
            //   - RELEASE: incoming is with_courier/returning/delivered/returned
            //     (genuine downstream progression — Bosta caught up)
            //   - HOLD through: exception/cancelled/terminated/lost (not "caught up")
            //   - Both branches require shipment_leg='forward' (C2/C3 correction)
            //
            // Monotonic-vs-created guard (CLAUDE.md invariant, added after the 2026-08-23
            // incident): independent of and evaluated AFTER the custody-lock branch above
            // (custody-lock still wins if both conditions somehow hold at once — untouched).
            // Bosta reuses codes 10/11/20 ("created") for both a genuine first dispatch AND
            // a "back at hub / re-route" event on a shipment that has already moved — a
            // static per-code mapping table can't tell those apart (Step 0 Part A finding).
            // So once shipment_status_history has ANY row for this shipment whose
            // internal_state isn't 'created' (with_courier, returning, exception, delivered,
            // returned, lost, terminated, cancelled — real progress of any kind, not just
            // with_courier), a later webhook mapping to 'created' resolves to 'exception'
            // instead — never silently re-opens the pickable state. shipment_status_history
            // is read here (append-only, unaffected by this very guard), never the live
            // internal_state column — reading the column would be circular, since it's
            // exactly the value this guard corrects.
            // Delivered exchange leg (ExchangeDeliveredLeg, D3): the FIRST branch — internal_state is kept whatever
            // Bosta reports next; raw / provider_state / last_synced_at and the history row below still record it.
            jdbc.update("""
                UPDATE shipments
                SET internal_state = CASE
                        WHEN %s
                        THEN internal_state
                        WHEN custody_locked_by_scan = true
                         AND shipment_leg = 'forward'
                         AND ?::shipment_internal_state = 'created'
                        THEN internal_state
                        WHEN ?::shipment_internal_state = 'created'
                         AND EXISTS (
                             SELECT 1 FROM shipment_status_history h
                             WHERE h.shipment_id = shipments.id
                               AND h.internal_state <> 'created'
                         )
                        THEN 'exception'::shipment_internal_state
                        ELSE ?::shipment_internal_state
                    END,
                    custody_locked_by_scan = CASE
                        WHEN custody_locked_by_scan = true
                         AND shipment_leg = 'forward'
                         AND ?::shipment_internal_state IN
                             ('with_courier','returning','delivered','returned')
                        THEN false
                        ELSE custody_locked_by_scan
                    END,
                    provider_state           = ?,
                    number_of_attempts       = ?,
                    failed_delivery_attempts = ?,
                    last_attempt_at          = ?::timestamptz,
                    last_failure_reason      = ?,
                    is_delayed               = ?,
                    sla_breached             = ?,
                    scheduled_at             = ?::timestamptz,
                    courier_name             = ?,
                    courier_phone            = ?,
                    raw                      = ?::jsonb,
                    last_synced_at           = now(),
                    returned_at              = CASE WHEN ? THEN now() ELSE returned_at END,
                    exception_code           = COALESCE(?, exception_code),
                    exception_reason         = COALESCE(?, exception_reason)
                WHERE id = ?
                """.formatted(ExchangeDeliveredLeg.FROZEN_CASE_SQL),
                // delivered exchange leg branch param (internal_state CASE arg 0)
                delivery.typeCode(),
                // custody-lock hold branch param (internal_state CASE arg 1)
                mapped.shipmentInternalState(),
                // monotonic-vs-created guard branch param (internal_state CASE arg 2)
                mapped.shipmentInternalState(),
                // else branch param (internal_state CASE arg 3, blind overwrite)
                mapped.shipmentInternalState(),
                // release branch param (custody_locked_by_scan CASE)
                mapped.shipmentInternalState(),
                delivery.stateCode(),
                af.totalAttempts(),
                af.failedDeliveryAttempts(),
                af.lastAttemptAt() != null ? af.lastAttemptAt().toString() : null,
                af.lastFailureReason(),
                af.isDelayed(), af.slaBreached(),
                af.scheduledAt(),
                af.courierName(), af.courierPhone(),
                delivery.raw().toString(), isReturnedState,
                fExceptionCode, fExceptionReason,
                resolvedShipment.id());
            // Analytics slice 3: the payload's wallet → settlement columns (monotonic).
            ShipmentSettlement.apply(jdbc, resolvedShipment.id(), delivery.raw());

            // S4 (d): Bosta ended this forward leg (48 Terminated / 49 Canceled / 104 Archived) — the order's skipped
            // Shopify numbers get one re-attempt (every S3 gate applies). Only a Bosta forward leg of the order.
            if (BostaFulfillmentLinkService.ENDED_CODES.contains(delivery.stateCode()) && resolvedShipment.orderId() != null) {
                List<java.util.Map<String, Object>> leg = jdbc.queryForList(
                    "SELECT tracking_number FROM shipments WHERE id = ? AND provider = 'bosta' AND shipment_leg = 'forward' " +
                    "  AND internal_state IN ('terminated', 'cancelled')", resolvedShipment.id());
                if (!leg.isEmpty()) {
                    BostaSupersede.requeueAfterLegEnded(jdbc, tenantId, resolvedShipment.orderId(),
                        (String) leg.get(0).get("tracking_number"));
                    endedLegOrder[0] = resolvedShipment.orderId();
                }
            }

            // 9.2 — Returns portal (V100): the forward leg's delivered timestamp, set ONCE —
            // never overwritten by a repeat or later 'delivered' event. Return legs and the
            // exchange paths (type 30, incl. the admin re-interpret) are deliberately excluded.
            if ("delivered".equals(mapped.shipmentInternalState()) && delivery.typeCode() != 30) {
                jdbc.update(
                    "UPDATE shipments SET delivered_at = now() " +
                    "WHERE id = ? AND shipment_leg = 'forward' AND delivered_at IS NULL",
                    resolvedShipment.id());
            }

            // 9.5 — History row for the delivery timeline (idempotent).
            jdbc.update("""
                INSERT INTO shipment_status_history
                    (tenant_id, shipment_id, internal_state, provider_state,
                     exception_code, exception_reason, webhook_event_id)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (webhook_event_id)
                    WHERE webhook_event_id IS NOT NULL
                DO NOTHING
                """,
                tenantId, resolvedShipment.id(),
                mapped.shipmentInternalState(), delivery.stateCode(),
                fExceptionCode, fExceptionReason,
                webhookEventId);
            return null;
        });
        // 2026-11-05: the order's stranded Bosta deliveries, re-matched from their stored raw (committed above).
        BostaRelink relink = endedLegOrder[0] != null && relinkProvider != null ? relinkProvider.getIfAvailable() : null;
        if (relink != null) relink.relinkAfterCommit(tenantId, endedLegOrder[0], "bosta_ended");

        // 9.6 — Populate consignee PII from Bosta receiver on every event that
        //       reaches this path (shipment already existed — tryMatchDelivery was
        //       called for the FIRST arrival only, so PII was never written for
        //       subsequent webhooks on pre-existing shipments, or for
        //       reconcile/manualLink-created shipments). COALESCE in the SQL means
        //       this is idempotent — existing values are never overwritten.
        if (resolvedShipment.orderId() != null) {
            shipmentLinkService.populateConsigneePii(
                resolvedShipment.orderId(), tenantId, delivery);
        }

        // 10. Move pieces — only if the mapping carries a piece-status change.
        //     The ledger's state-machine guard is the idempotency backstop:
        //       • current==target  → fast skip, no DB write.
        //       • StateConflictException(actual==target) → concurrent worker already applied, no-op.
        //       • StateConflictException(actual!=target) → unexpected state, log + skip.
        //       • IllegalTransitionException → no legal path to target from current, log + skip.
        //
        //     Return legs (shipment_leg='return', CRP type 25) never reach this step —
        //     their courier states update the shipment row only (above), and only an
        //     intake scan moves a delivered piece (CLAUDE.md scan-as-truth invariant).
        //     The piece query below is order-scoped, so a CRP at state 46 used to move
        //     every delivered piece on the order, including items the customer kept.
        //     Checked here, not at the call sites, so all three callers inherit it.
        String targetDb = mapped.pieceStatusAfter();
        String leg = tx.execute(s -> jdbc.query(
            "SELECT shipment_leg FROM shipments WHERE id = ?",
            rs -> rs.next() ? rs.getString(1) : null,
            resolvedShipment.id()));
        if (targetDb != null && "return".equals(leg)) {
            log.debug("Return leg {} — courier state {} applied to shipment only, no piece moves",
                resolvedShipment.id(), delivery.stateCode());
        }
        if (targetDb != null && frozen[0]) {
            log.info("Exchange leg {} is delivered — Bosta state {} recorded, internal state and pieces unchanged",
                resolvedShipment.id(), delivery.stateCode());
        }
        if (targetDb != null && !"return".equals(leg) && !frozen[0]) {
            PieceStatus targetStatus = PieceStatus.fromDb(targetDb);
            String metaJson = String.format(
                "{\"provider_state\":%d,\"order_type\":\"%s\",\"attempts\":%d}",
                delivery.stateCode(), delivery.type(), delivery.numberOfAttempts());

            List<PieceRow> pieces = tx.execute(s -> jdbc.query("""
                SELECT p.id, p.status::text AS status
                FROM pieces p
                JOIN allocations a  ON a.piece_id  = p.id
                JOIN order_items oi ON oi.id        = a.order_item_id
                WHERE oi.order_id = ?
                  AND a.status IN ('active', 'packed')
                """,
                (rs, i) -> new PieceRow(rs.getString("id"), rs.getString("status")),
                resolvedShipment.orderId()));

            for (PieceRow pr : pieces) {
                PieceStatus current = PieceStatus.fromDb(pr.status());

                if (current == targetStatus) {
                    // Already at target — idempotent no-op, no DB write.
                    log.debug("Piece {} already at {}, webhook {} — skipping",
                        pr.id(), targetStatus, webhookEventId);
                    continue;
                }

                // 123ru7v2cc0 commit 2: a piece the courier brings back records where it lands — its current
                // location, else the main warehouse. Every other courier state records no location (unchanged).
                UUID eventLocation = targetStatus == PieceStatus.RETURN_PENDING_INSPECTION
                    ? tx.execute(s -> com.traceability.inventory.PieceEventLocation.currentOrMain(jdbc, tenantId, pr.id()))
                    : null;
                TransitionContext ctx = new TransitionContext(
                    resolvedShipment.orderId(), resolvedShipment.id(), eventLocation,
                    resolvedShipment.orderId(), metaJson);

                try {
                    ledger.transition(pr.id(), current, targetStatus, "courier_update", null, ctx);
                    log.debug("Piece {} {} → {} via webhook {}",
                        pr.id(), current, targetStatus, webhookEventId);
                    // Step 5a: the piece really left Traced custody (Bosta picked it up, or
                    // reported the doorstep swap first) — the Shopify decrement for an internal
                    // exchange replacement (no-op for any other order; once per piece).
                    if (com.traceability.inventory.ShopifyInventoryService.leavesCustody(current, targetStatus)) {
                        String pieceId = pr.id();
                        com.traceability.inventory.ShopifyInventoryService.afterCommit(() ->
                            shopifyInventory.onExchangeReplacementDispatched(tenantId, pieceId));
                    }
                } catch (StateConflictException e) {
                    if (e.getActual() == targetStatus) {
                        // Concurrent duplicate already applied this transition.
                        log.debug("Piece {} already at {} (concurrent), webhook {} — no-op",
                            pr.id(), targetStatus, webhookEventId);
                    } else {
                        log.warn("Piece {} in unexpected state {} for target {}, webhook {} — skipping",
                            pr.id(), e.getActual(), targetStatus, webhookEventId);
                    }
                } catch (IllegalTransitionException e) {
                    // Piece has no legal path to target from its current state.
                    // This is expected for pieces already past the target state (e.g.
                    // a stale 'with_courier' event arriving after 'delivered').
                    log.warn("Illegal transition {} → {} for piece {}, webhook {} — skipping",
                        current, targetStatus, pr.id(), webhookEventId);
                }
            }
        }

        // 10.5 — Queue-gating-not-traced: runs UNCONDITIONALLY, regardless of whether
        // step 10 found any pieces. The not-traced case IS zero allocations/pieces, so
        // gating this on "pieces found" would make it never fire for exactly the orders
        // it exists to catch. Self-contained (re-derives the latest forward shipment
        // itself) — see NotTracedTagger javadoc.
        if (resolvedShipment.orderId() != null) {
            notTracedTagger.maybeTagNotTraced(resolvedShipment.orderId(), tenantId);
        }
    }

    // ---- S3b: a freshly committed exchange leg follows Bosta's current state ----

    /**
     * S3b (2026-11-19) — see {@link com.traceability.inventory.ExchangeLegAdvancer}. Called after the committing
     * transaction (ExchangeService.commit / the shadow links), under the tenant. Only a FRESH leg: forward, still
     * 'created' and with no status history at all (nothing has ever been applied to it). Its exchange's stored raw goes
     * through the type-30 interpreter's FURTHEST-recognised-step reading (2026-11-22,
     * ExchangeStateInterpreter#interpretFurthestForwardLeg — the live path keeps the latest step) and the SAME
     * {@link #applyMappedState} writer a Bosta update uses (webhookEventId null, like
     * {@link #reinterpretExchangeForwardLeg}); no recognised step past 'new' ("Pickup requested") applies nothing (an
     * exchange with only unknown steps past pickup is never committed in the first place — ExchangeBostaStep). A just-committed order has no
     * allocations, so no piece moves, no ledger write and no Shopify write (the exchange-dispatch decrement is a piece
     * hook) happen; the order's own status is never written here.
     */
    @Override
    public void advanceAtCommit(UUID tenantId, String trackingNumber) {
        // ONE new transaction (REQUIRES_NEW) around the read AND the write: called after the committing transaction, a
        // REQUIRED template would join that committed transaction with no tenant set (see txNew). Every tx.execute
        // inside applyMappedState joins this one, so the advance is all or nothing.
        txNew.execute(st -> { advanceFreshLeg(tenantId, trackingNumber); return null; });
    }

    private void advanceFreshLeg(UUID tenantId, String trackingNumber) {
        record FreshLeg(UUID id, UUID orderId, String raw) {}
        FreshLeg leg = jdbc.query(
            "SELECT s.id, s.order_id, e.raw::text AS raw FROM shipments s " +
            "JOIN exchanges e ON e.tenant_id = s.tenant_id AND e.tracking_number = s.tracking_number " +
            "WHERE s.tracking_number = ? AND s.tenant_id = ? AND s.provider = 'bosta' AND s.shipment_leg = 'forward' " +
            "  AND s.internal_state = 'created' " +
            "  AND NOT EXISTS (SELECT 1 FROM shipment_status_history h WHERE h.shipment_id = s.id)",
            rs -> rs.next() ? new FreshLeg(rs.getObject("id", UUID.class), rs.getObject("order_id", UUID.class),
                rs.getString("raw")) : null,
            trackingNumber, tenantId);
        if (leg == null || leg.raw() == null) return;
        JsonNode raw;
        try {
            raw = mapper.readTree(leg.raw());
        } catch (Exception e) {
            log.warn("advanceAtCommit: malformed exchange raw for {} — leg left as it is", trackingNumber);
            return;
        }
        // S3b follow-up (2026-11-22): the FURTHEST recognised step, not the latest — a latest "exchanged" / "rescheduled"
        // after picked_up / out_for_exchange still places the leg (else it would stay 'created' and pickable).
        java.util.Optional<BostaStateMapper.MappedState> interpreted = exchangeStateInterpreter.interpretFurthestForwardLeg(raw);
        if (interpreted.isEmpty() || "created".equals(interpreted.get().shipmentInternalState())) return;
        applyMappedState(null, tenantId, BostaDelivery.fromRaw(trackingNumber, raw), interpreted.get(),
            new ShipmentRow(leg.id(), leg.orderId()));
        log.info("Exchange {}: leg advanced at commit → {} (provider_state={})", trackingNumber,
            interpreted.get().shipmentInternalState(), raw.path("state").path("code").asInt(-1));
    }

    // ---- one-off repair (2026-11-24): exchange replacement legs advance-at-commit never reached ----

    /** One leg's repair outcome — see {@link #repairExchangeLeg}. */
    public record LegRepair(String verdict, String state, Integer bostaCode, String detail) {}

    /** Hold reason written on a replacement order the repair can't place (shown on the order like any hold). */
    public static final String REPAIR_HOLD_REASON = "Bosta shows this exchange already moved — check it in Bosta";

    /**
     * ExchangeLegRepairService only (one AWB, under the caller's tenant, ONE new transaction). The replacement
     * order's newest forward Bosta leg (internal:exchange:<AWB>), still 'created' with no history past 'created':
     * <ul>
     *   <li>pieces reserved / packed for the order → LEFT_FOR_PERSON (never moved: no ledger, no Shopify);</li>
     *   <li>Bosta's FURTHEST recognised step past "Pickup requested" (the advance-at-commit reading, from the newer of
     *       the leg's and the exchange's stored raw) → ADVANCED (the same applyMappedState writer, webhookEventId null);</li>
     *   <li>only unknown steps past "Pickup requested" (ExchangeBostaStep.unknownPastPickup) → HELD: the order is put
     *       on hold (on_hold — PICKABLE_SHIPMENT_GATE / WaybillResolver ON_HOLD keep it out of picking) with
     *       {@link #REPAIR_HOLD_REASON}; a person releases it;</li>
     *   <li>still at "Pickup requested" → PICKUP_REQUESTED (correctly pickable, untouched).</li>
     * </ul>
     * Dry run ({@code apply} false) writes nothing and answers WOULD_ADVANCE / WOULD_HOLD. Never a Bosta call.
     */
    public LegRepair repairExchangeLeg(UUID tenantId, String trackingNumber, boolean apply) {
        return txNew.execute(st -> {
            record Leg(UUID id, UUID orderId, String state, boolean onHold, boolean movedHistory, boolean reserved,
                       String shipRaw, String exRaw, boolean regressed, boolean piecesNotDelivered,
                       Integer providerState) {}
            Leg leg = jdbc.query(
                "SELECT s.id, s.order_id, s.internal_state::text AS state, o.on_hold, s.provider_state, " +
                "  EXISTS (SELECT 1 FROM shipment_status_history h WHERE h.shipment_id = s.id " +
                "          AND h.internal_state <> 'created') AS moved_history, " +
                "  EXISTS (SELECT 1 FROM order_items oi JOIN allocations a ON a.order_item_id = oi.id " +
                "          WHERE oi.order_id = o.id AND oi.tenant_id = o.tenant_id AND a.status IN ('active','packed')) AS reserved, " +
                "  s.raw::text AS ship_raw, e.raw::text AS ex_raw, " +
                "  (" + ExchangeDeliveredLeg.regressedSql("s") + ") AS regressed, " +
                "  EXISTS (SELECT 1 FROM order_items oi JOIN allocations a ON a.order_item_id = oi.id " +
                "          JOIN pieces p ON p.id = a.piece_id " +
                "          WHERE oi.order_id = o.id AND oi.tenant_id = o.tenant_id AND a.status IN ('active','packed') " +
                "            AND p.status <> 'delivered') AS pieces_not_delivered " +
                "FROM merchant_orders o " +
                "JOIN shipments s ON s.order_id = o.id AND s.tenant_id = o.tenant_id AND s.shipment_leg = 'forward' " +
                "LEFT JOIN exchanges e ON e.tenant_id = o.tenant_id AND e.tracking_number = ? " +
                "WHERE o.tenant_id = ? AND o.external_id = ? AND s.provider = 'bosta' " +
                "ORDER BY s.created_at DESC, s.id DESC LIMIT 1",
                rs -> rs.next() ? new Leg(rs.getObject("id", UUID.class), rs.getObject("order_id", UUID.class),
                    rs.getString("state"), rs.getBoolean("on_hold"), rs.getBoolean("moved_history"),
                    rs.getBoolean("reserved"), rs.getString("ship_raw"), rs.getString("ex_raw"),
                    rs.getBoolean("regressed"), rs.getBoolean("pieces_not_delivered"),
                    (Integer) rs.getObject("provider_state")) : null,
                trackingNumber, tenantId, "internal:exchange:" + trackingNumber);
            if (leg == null) return new LegRepair("NOT_FOUND", null, null, "no replacement order with a Bosta leg for this AWB");
            JsonNode raw = newerRaw(leg.shipRaw(), leg.exRaw());
            Integer code = raw == null ? null : raw.path("state").path("code").asInt(-1);
            // D3 (2026-12-02): a delivered exchange leg that went back before ExchangeDeliveredLeg existed is put back to
            // 'delivered' through the same writer — no piece target (its pieces must already be delivered, else a
            // person looks), so no ledger write and no exchange-dispatch claim.
            if (leg.regressed()) {
                // 2026-12-03 (prod 7691061285): ONLY the leg's own stored payload — never the exchanges snapshot, which
                // is whatever Bosta said when the exchange row was made. Writing it back through applyMappedState
                // leaves raw / provider_state as they are: the restore changes internal_state only.
                JsonNode own = parse(leg.shipRaw());
                Integer ownCode = own == null ? null : own.path("state").path("code").asInt(-1);
                String hold = own != null && exchangeStateInterpreter.isOnHold(own)
                    ? "on hold at Bosta — exchange_return_refused raised from the stored raw" : null;
                if (leg.piecesNotDelivered()) return new LegRepair("LEFT_FOR_PERSON", leg.state(), ownCode,
                    "was delivered, went back to " + leg.state() + ", but a piece of the order isn't delivered");
                if (own == null || own.path("state").path("code").asInt(-1) < 0)
                    return new LegRepair("LEFT_FOR_PERSON", leg.state(), ownCode, "no stored Bosta raw on the leg");
                if (!apply) return new LegRepair("WOULD_RESTORE_DELIVERED", "delivered", ownCode, hold);
                // provider_state is written back as the column already holds it (it can differ from the payload's
                // code — prod 7691061285: 24 vs 105), so raw and provider_state stay byte-equal.
                BostaDelivery d = BostaDelivery.fromRaw(trackingNumber, own);
                int keep = leg.providerState() != null ? leg.providerState() : d.stateCode();
                applyMappedState(null, tenantId,
                    new BostaDelivery(d.trackingNumber(), keep, d.type(), d.numberOfAttempts(), d.businessReference(),
                        d.shopifyOrderId(), d.raw()),
                    BostaStateMapper.MappedState.of("delivered", null), new ShipmentRow(leg.id(), leg.orderId()));
                String now = jdbc.queryForObject("SELECT internal_state::text FROM shipments WHERE id = ?", String.class, leg.id());
                return new LegRepair("RESTORED_DELIVERED", now, ownCode, hold);
            }
            if (!"created".equals(leg.state())) return new LegRepair("ALREADY_PLACED", leg.state(), code,
                raw != null && exchangeStateInterpreter.isOnHold(raw)
                    ? "on hold at Bosta — exchange_return_refused raised from the stored raw" : null);
            if (leg.movedHistory()) return new LegRepair("LEFT_FOR_PERSON", leg.state(), code, "history past 'created' but the leg is 'created'");
            if (leg.reserved()) return new LegRepair("LEFT_FOR_PERSON", leg.state(), code, "pieces reserved / packed for the replacement");
            if (raw == null) return new LegRepair("LEFT_FOR_PERSON", leg.state(), code, "no stored Bosta raw");
            java.util.Optional<BostaStateMapper.MappedState> furthest = exchangeStateInterpreter.interpretFurthestForwardLeg(raw);
            if (furthest.isPresent() && !"created".equals(furthest.get().shipmentInternalState())) {
                String to = furthest.get().shipmentInternalState();
                if (!apply) return new LegRepair("WOULD_ADVANCE", to, code, null);
                applyMappedState(null, tenantId, BostaDelivery.fromRaw(trackingNumber, raw), furthest.get(),
                    new ShipmentRow(leg.id(), leg.orderId()));
                String now = jdbc.queryForObject("SELECT internal_state::text FROM shipments WHERE id = ?", String.class, leg.id());
                return new LegRepair("ADVANCED", now, code, null);
            }
            if (com.traceability.inventory.ExchangeBostaStep.unknownPastPickup(raw)) {
                if (leg.onHold()) return new LegRepair("HELD", leg.state(), code, "already on hold");
                if (!apply) return new LegRepair("WOULD_HOLD", leg.state(), code, "only steps Traced doesn't know past pickup");
                jdbc.update("UPDATE merchant_orders SET on_hold = true, hold_reason = ? " +
                    "WHERE id = ? AND tenant_id = ? AND on_hold = false", REPAIR_HOLD_REASON, leg.orderId(), tenantId);
                return new LegRepair("HELD", leg.state(), code, "only steps Traced doesn't know past pickup");
            }
            return new LegRepair("PICKUP_REQUESTED", leg.state(), code, "Bosta still at Pickup requested — correctly pickable");
        });
    }

    /** The stored raw Bosta updated last, else whichever parses — {@link #newer}. */
    private JsonNode newerRaw(String shipmentsRaw, String exchangesRaw) {
        return newer(parse(shipmentsRaw), parse(exchangesRaw));
    }

    /**
     * Which of the leg's stored payload and the exchanges snapshot Bosta updated last. 2026-12-03: real instants,
     * never text — Bosta's v0 updatedAt is a JS date ("Sat Nov 21 2026 21:45:25 GMT+0000 (…)"), which sorts by
     * weekday as text (prod 7691061285 picked a 5 Nov snapshot over the 21 Nov payload). Parsed by
     * {@link PreConnectDeliveryFilter#parseBostaTime} (THE Bosta time parser). When either side can't be read, or they
     * are equal, the shipments payload wins.
     */
    static JsonNode newer(JsonNode shipments, JsonNode exchanges) {
        if (shipments == null) return exchanges;
        if (exchanges == null) return shipments;
        java.time.Instant is = PreConnectDeliveryFilter.parseBostaTime(shipments.path("updatedAt").asText(null));
        java.time.Instant ie = PreConnectDeliveryFilter.parseBostaTime(exchanges.path("updatedAt").asText(null));
        if (is == null || ie == null) return shipments;
        return ie.isAfter(is) ? exchanges : shipments;
    }

    private JsonNode parse(String json) {
        if (json == null) return null;
        try { return mapper.readTree(json); } catch (Exception e) { return null; }
    }

    // ---- admin: re-interpret a stuck exchange forward leg (Step 3C-fix Part 2) ----

    /**
     * OWNER-gated (BostaController), tenant-scoped: for a type-30 exchange forward
     * shipment, re-runs {@link ExchangeStateInterpreter#interpretForwardLeg} against the
     * ALREADY-STORED {@code raw} and applies the result through the SAME
     * {@link #applyMappedState} writer the live webhook pipeline uses — real
     * provider_state (read from the stored raw's own state.code, not invented), real
     * shipment_status_history row via the normal path, real piece transitions if any
     * allocation exists. No fresh Bosta API call (the point is to re-derive from data
     * already ingested), no fabricated webhook_events row — webhookEventId=null is a
     * legitimate nullable FK (see {@link #applyMappedState}'s note), not fabricated data.
     *
     * The state-flip attempt is still guarded to {@code internal_state='created'} —
     * unchanged, idempotent for the reasons documented below. Step 4-close bug #1 fix:
     * {@link #attemptMatch} is now called UNCONDITIONALLY before returning, regardless of
     * whether a flip happened — mirroring the live webhook path's own unconditional call
     * (see {@code process()}'s post-pack per-leg branch, right after its interpret/apply
     * if-else). Before this fix, an admin-unstuck exchange whose forward leg had already
     * progressed past 'created' (the normal case seconds after a successful reinterpret)
     * sat at {@code exchanges.status='mapped'} forever — this method returned before ever
     * reaching a match attempt. attemptMatch() has its own OPEN_FOR_MATCHING gate and
     * returnSpecs-not-ready early-bail, so calling it here — on a fresh flip, an
     * already-flipped row, or a row this call found nothing to flip for — is safe and
     * idempotent, exactly as it is on every live webhook.
     *
     * The shipment lookup itself is intentionally NOT scoped to internal_state='created'
     * (widened from the pre-Step-4-close version): a caller re-invoking this on an
     * already-progressed row (e.g. re-running it minutes after a first successful call)
     * must still reach the attemptMatch() call below, not bail out at "not found" before
     * ever attempting a match.
     *
     * @return true if a state transition was applied; false if the shipment doesn't exist
     *         for this tracking/tenant, isn't shipment_leg='forward', its raw is
     *         unparseable, its internal_state is already past 'created' (nothing to flip),
     *         or the interpreter still doesn't recognize its current timeline (fail-safe —
     *         never guessed, same as the live pipeline). A match attempt is made either way.
     */
    public boolean reinterpretExchangeForwardLeg(String trackingNumber) {
        UUID tenantId = TenantContext.require();

        record StuckShipment(UUID id, UUID orderId, String internalState, String rawJson) {}
        StuckShipment shipment = tx.execute(s -> jdbc.query(
            "SELECT id, order_id, internal_state::text AS internal_state, raw::text AS raw " +
            "FROM shipments WHERE tracking_number = ? AND tenant_id = ? AND provider = 'bosta' AND shipment_leg = 'forward'",
            rs -> rs.next() ? new StuckShipment(
                rs.getObject("id", UUID.class), rs.getObject("order_id", UUID.class),
                rs.getString("internal_state"), rs.getString("raw")) : null,
            trackingNumber, tenantId));
        if (shipment == null) {
            log.info("reinterpretExchangeForwardLeg: {} not found, not tenant-owned, or not " +
                "shipment_leg='forward' — nothing to do, no match attempt possible",
                trackingNumber);
            return false;
        }

        boolean applied = false;
        if ("created".equals(shipment.internalState())) {
            JsonNode raw = null;
            try {
                raw = mapper.readTree(shipment.rawJson());
            } catch (Exception e) {
                log.warn("reinterpretExchangeForwardLeg: malformed stored raw for {} — skipping the flip",
                    trackingNumber, e);
            }
            if (raw != null) {
                java.util.Optional<BostaStateMapper.MappedState> interpreted =
                    exchangeStateInterpreter.interpretForwardLeg(raw);
                if (interpreted.isPresent()) {
                    BostaDelivery delivery = BostaDelivery.fromRaw(trackingNumber, raw);
                    ShipmentRow resolvedShipment = new ShipmentRow(shipment.id(), shipment.orderId());
                    applyMappedState(null, tenantId, delivery, interpreted.get(), resolvedShipment);
                    log.info("reinterpretExchangeForwardLeg: {} → {} (provider_state={})",
                        trackingNumber, interpreted.get().shipmentInternalState(), delivery.stateCode());
                    applied = true;
                } else {
                    log.info("reinterpretExchangeForwardLeg: {} still unrecognized by the interpreter " +
                        "(raw.timeline has no completed milestone this map knows) — no flip applied",
                        trackingNumber);
                }
            }
        } else {
            log.info("reinterpretExchangeForwardLeg: {} already at internal_state={} — no flip needed; " +
                "still attempting a match (bug #1 fix)", trackingNumber, shipment.internalState());
        }

        // Bug #1 fix — see javadoc above: unconditional, not gated on `applied`.
        exchangeMatchService.attemptMatch(trackingNumber);

        return applied;
    }

    // ---- helpers -----------------------------------------------------------

    /** webhook_events.source written only by BostaFulfillmentLinkService. */
    public static final String FULFILLMENT_SOURCE = "shopify_fulfillment";

    private static UUID parseUuid(String s) {
        if (s == null || s.isBlank()) return null;
        try { return UUID.fromString(s.trim()); } catch (IllegalArgumentException e) { return null; }
    }

    // Package-private so NotCreatedFlagRecoveryTest can call it directly.
    void recordUnlinked(UUID tenantId, String trackingNumber,
                        BostaDelivery delivery, long webhookEventId, String matchReason) {
        // ON CONFLICT upsert against uix_unlinked_active_per_tracking (V34).
        // Re-running backfill or redelivering a webhook for the same unmatched tracking
        // updates the existing row instead of inserting a duplicate.
        // first_seen_at and webhook_event_id are intentionally preserved from the first insert.
        tx.execute(s -> {
            // Count before the upsert to distinguish first arrival from a state update.
            // xmax is NOT safe for this: RETURNING xmax = 0 on both INSERT and ON CONFLICT
            // DO UPDATE, because both create a new tuple version with xmax = 0. A count-before
            // read is deterministic under READ COMMITTED and safe under the session-mode pooler
            // (:5432) — all three statements share one backend connection per transaction.
            Integer existing = jdbc.queryForObject(
                "SELECT COUNT(*) FROM unlinked_bosta_deliveries " +
                "WHERE tenant_id = ? AND tracking_number = ? AND resolved = false",
                Integer.class, tenantId, trackingNumber);
            boolean isFirstArrival = (existing == null || existing == 0);

            // matcher_version stamps the current matching-logic deploy. Guard 3 in
            // BostaIngestionHelper blocks re-enqueue when version = current (already retried).
            // On upsert (state update, same tracking), matcher_version is refreshed to current
            // so the steady-state guard re-arms after the retry fires.
            jdbc.update("""
                INSERT INTO unlinked_bosta_deliveries
                    (tenant_id, tracking_number, business_reference,
                     bosta_state_code, bosta_order_type, raw, webhook_event_id, match_reason,
                     matcher_version)
                VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?)
                ON CONFLICT (tenant_id, tracking_number) WHERE resolved = false
                DO UPDATE SET
                    bosta_state_code   = EXCLUDED.bosta_state_code,
                    bosta_order_type   = EXCLUDED.bosta_order_type,
                    business_reference = EXCLUDED.business_reference,
                    raw                = EXCLUDED.raw,
                    match_reason       = EXCLUDED.match_reason,
                    matcher_version    = EXCLUDED.matcher_version,
                    last_seen_at       = now()
                """,
                tenantId, trackingNumber, delivery.businessReference(),
                delivery.stateCode(), delivery.type(), delivery.raw().toString(),
                webhookEventId, matchReason, matcherVersionHolder.get());

            // FR-4.4: on first arrival only, clear the 'not_created' flag on any order
            // whose number matches this delivery's businessReference. This lets the reconcile
            // job retry linking on the next 5-minute cycle via its normal manualLink() path.
            // Guard: isFirstArrival=false for ON CONFLICT DO UPDATE (state changes on the same
            // tracking number) — prevents flag oscillation where every Bosta state update
            // re-clears the flag and the order ping-pongs between not_created and null.
            if (isFirstArrival
                    && delivery.businessReference() != null
                    && !delivery.businessReference().isBlank()) {
                String ref     = delivery.businessReference();
                String stripped = ref.startsWith("#") ? ref.substring(1) : ref;
                String hashed   = "#" + stripped;
                int cleared = jdbc.update(
                    "UPDATE merchant_orders " +
                    "SET bosta_link_status = NULL, bosta_link_attempts = 0, bosta_link_last_check = NULL " +
                    "WHERE tenant_id = ? " +
                    "  AND bosta_link_status = 'not_created' " +
                    "  AND (number = ? OR number = ? OR number = ? OR external_id = ?)",
                    tenantId, ref, stripped, hashed, ref);
                if (cleared > 0) {
                    log.info("recordUnlinked: cleared not_created flag on {} order(s) for " +
                        "businessRef='{}' — first arrival of tracking {}",
                        cleared, ref, trackingNumber);
                }
            }
            return null;
        });
    }

    /**
     * Rate limit → reschedule (2026-10-04, V135). Counts the reschedule on the still-pending event and
     * schedules process() again after max(retry-after, 60 s × 2^(n−1)) capped at
     * bosta.webhook.rate-limit-max-delay-seconds, plus a random jitter that grows with n so a burst of
     * events doesn't all come back in the same second. After bosta.webhook.rate-limit-max-retries
     * reschedules the event is marked failed (the error names the cause).
     */
    private void rescheduleRateLimited(long id, UUID tenantId, String trackingNumber, long retryAfterSeconds) {
        Integer n = tx.execute(s -> jdbc.query(
            "UPDATE webhook_events SET rate_limit_retries = rate_limit_retries + 1 " +
            "WHERE id = ? AND status = 'pending' RETURNING rate_limit_retries",
            rs -> rs.next() ? rs.getInt(1) : null, id));
        if (n == null) return;   // no longer pending — nothing to reschedule
        if (n > rateLimitMaxRetries || jobScheduler == null) {
            markFailed(id, "Bosta fetch error: Bosta rate limit — gave up after " + (n - 1)
                + " reschedules (retry after " + retryAfterSeconds + "s)");
            log.warn("Webhook {}: tracking {} still rate limited after {} reschedules — marked failed",
                id, trackingNumber, n - 1);
            return;
        }
        long backoff = Math.min(rateLimitMaxDelaySeconds,
            Math.max(Math.max(1, retryAfterSeconds), 60L << Math.min(n - 1, 10)));
        long jitter = rateLimitJitterSeconds <= 0 ? 0
            : java.util.concurrent.ThreadLocalRandom.current().nextLong(rateLimitJitterSeconds * Math.min(n, 5) + 1);
        long delay = backoff + jitter;
        java.time.Instant at = java.time.Instant.now().plusSeconds(delay);
        tx.execute(s -> jdbc.update(
            "UPDATE webhook_events SET rate_limited_until = ?, error = ? WHERE id = ? AND status = 'pending'",
            java.sql.Timestamp.from(at),
            "rate_limited: retry " + n + " of " + rateLimitMaxRetries + " in " + delay + "s (retry after "
                + retryAfterSeconds + "s)", id));
        final BostaWebhookJob self = this;
        final long eventId = id;
        final UUID tenant = tenantId;
        jobScheduler.schedule(at, () -> self.process(eventId, tenant));
        log.info("Webhook {}: tracking {} rate limited — rescheduled in {}s (retry {} of {})",
            id, trackingNumber, delay, n, rateLimitMaxRetries);
    }

    private void markFailed(long id, String error) {
        tx.execute(s -> {
            jdbc.update(
                "UPDATE webhook_events SET status = 'failed', error = ?, processed_at = now() WHERE id = ?",
                error, id);
            return null;
        });
    }

    private void markSkipped(long id, String reason) {
        tx.execute(s -> {
            jdbc.update("UPDATE webhook_events SET status = 'skipped', error = ?, processed_at = now() WHERE id = ?",
                reason, id);
            return null;
        });
    }

    private void markDuplicate(long id, String note) {
        tx.execute(s -> {
            jdbc.update(
                "UPDATE webhook_events " +
                "SET status = 'processed', processed_at = now(), error = ? " +
                "WHERE id = ?",
                note, id);
            return null;
        });
    }

    private void markProcessed(long id, String idemKey, String note) {
        // matcher_version stamps the current deploy on unlinked outcomes so step 4
        // can distinguish "already retried with this logic" (block) from "old logic
        // produced this unlinked result" (allow one retry after deploy).
        try {
            tx.execute(s -> {
                jdbc.update(
                    "UPDATE webhook_events " +
                    "SET status = 'processed', external_event_id = ?, processed_at = now(), " +
                    "  error = ?, matcher_version = ? " +
                    "WHERE id = ?",
                    idemKey, note, matcherVersionHolder.get(), id);
                return null;
            });
        } catch (DuplicateKeyException e) {
            // Another concurrent worker already claimed this idem key (same race as step 11).
            // The delivery was processed by that worker — mark this event processed without
            // setting external_event_id a second time.
            log.debug("markProcessed: idem key already claimed for event {} — concurrent duplicate", id);
            tx.execute(s -> {
                jdbc.update(
                    "UPDATE webhook_events " +
                    "SET status = 'processed', processed_at = now(), error = 'concurrent duplicate' " +
                    "WHERE id = ?",
                    id);
                return null;
            });
        }
    }

    public static String sha256(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException("SHA-256 not available", e);
        }
    }
}
