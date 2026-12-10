package com.traceability.inventory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.account.AuditService;
import com.traceability.billing.entitlements.PlanUsage;
import com.traceability.tenancy.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * ONE-OFF ops runner (approved by Marawan 2026-12-10): voids Soccer Corner's placeholder "Mystery kit" stock — every
 * AVAILABLE piece of the 3 Mystery kit products from count-only receipt 75e9dc96-… (12,000 pieces, 12 variants × 1,000)
 * — and sends Shopify the normal void-correction −1 per piece. Tenant, products and receipt are hard-coded; nothing
 * else can ever be touched. Off unless {@code traced.ops.mystery-kit-void.enabled} (default false).
 *
 * Steps (each its own call; Marawan reviews between them):
 *   dry_run — per variant: in-scope pieces, labelled / unlabelled, what {@link PieceShopifyRules#countedAtMain} decides
 *             (send / skip + reason), the Shopify −N; out-of-scope pieces of the same products; billing count now and
 *             after. Writes nothing.
 *   void    — Phase 1. Batches of {@link #BATCH} pieces, one transaction each: lock the piece, re-check it (available,
 *             from the receipt, of the products — else skipped), claim the void_correction (claim-before-call, the
 *             existing {@link ShopifyInventoryService#claimPieceDeparture}: 'queued' or 'skipped' + reason), then
 *             {@code ledger.transition(available → voided)}, then the audit row. Claim and transition commit or roll
 *             back together. NO after-commit push: claims stay 'queued' until Phase 2. Approved exception, THIS RUNNER
 *             ONLY: no {@link UntaggedPieces#refuse} (the public void endpoint keeps its label check).
 *   push    — Phase 2. The 'queued' void_correction claims of the voided in-scope pieces, one at a time through the
 *             existing {@link ShopifyInventoryService#pushPieceClaimNow} (→ pushVoidCorrection, −1), paced at
 *             {@code pace-ms} (500 = 2 pieces/s). THROTTLED → back off and re-send the same claim (definite, nothing
 *             applied); STOP on failed_ambiguous, any other failure (userErrors, 4xx, not sent), a skip, updates held.
 *             A re-run continues from the remaining 'queued' claims.
 *
 * Double send: the sweep (PieceShopifySweepJob) and Phase 2 both go through pushPieceClaimNow, whose first step is ONE
 * conditional UPDATE … SET status = 'pending' WHERE id = ? AND (status = 'queued' OR (status = 'failed' AND …))
 * RETURNING — under READ COMMITTED the second UPDATE waits for the first, re-reads 'pending' and updates 0 rows, so
 * only one sender ever calls Shopify for a claim. Phase 2 sees that as 'pending' and waits for the other sender.
 *
 * Actor: the ops / system actor (null user, metadata actor "ops", requested_by "owner") — the owner pressed nothing.
 */
@Service
public class MysteryKitVoidRunner {

    private static final Logger log = LoggerFactory.getLogger(MysteryKitVoidRunner.class);

    static final UUID TENANT_ID = UUID.fromString("9f7a8481-6f33-40bb-813e-f24737c608b7");
    static final List<UUID> PRODUCT_IDS = List.of(
        UUID.fromString("42d75d90-3446-4799-98cc-f43a1598172b"),   // Mystery kit ( 1 Pieces )
        UUID.fromString("84195881-064e-4558-8faf-d564c47330cf"),   // Mystery kit ( 2 Pieces )
        UUID.fromString("e4f5612c-b66b-481e-9d0b-15f4df7d162b"));  // Mystery kit ( 3 Pieces)
    static final UUID RECEIPT_ID = UUID.fromString("75e9dc96-7ffe-44ea-9319-e52e46d9a926");

    static final String REASON = "other";
    static final String NOTE = "placeholder stock (Mystery kit), owner request 2026-12-10, ops one-off";
    static final int BATCH = 250;
    static final int PROGRESS_EVERY = 250;
    static final String LOG = "MYSTERY_KIT_VOID";

    private static final String PRODUCTS_SQL = "(?, ?, ?)";

    /** The pieces this runner may void: the tenant's AVAILABLE pieces of the 3 products from the receipt. */
    static final String SCOPE_SQL =
        "SELECT p.id, p.variant_id FROM pieces p " +
        "JOIN variants v ON v.id = p.variant_id AND v.tenant_id = p.tenant_id " +
        "WHERE p.tenant_id = ? AND v.product_id IN " + PRODUCTS_SQL + " " +
        "  AND p.status = 'available' AND p.receipt_id = ? " +
        "ORDER BY p.variant_id, p.id";

    private final JdbcTemplate jdbc;
    private final InventoryLedger ledger;
    private final ShopifyInventoryService shopifyInventory;
    private final AuditService audit;
    private final TransactionTemplate tx;
    private final ObjectMapper mapper;

    private final boolean enabled;
    private long paceMs;
    private long throttleBaseMs;
    private long throttleMaxMs;
    private int maxThrottles;
    private long pendingWaitMs;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile Map<String, Object> lastResult;

    /** Test seams: how to wait, and a hook run inside a Phase 1 transaction after each piece's void. */
    interface Sleeper { void sleep(long ms) throws InterruptedException; }
    private Sleeper sleeper = Thread::sleep;
    private Consumer<String> afterPieceVoided = id -> {};
    private int batchSize = BATCH;

    public MysteryKitVoidRunner(JdbcTemplate jdbc, InventoryLedger ledger, ShopifyInventoryService shopifyInventory,
                                AuditService audit, PlatformTransactionManager txm, ObjectMapper mapper,
                                @Value("${traced.ops.mystery-kit-void.enabled:false}") boolean enabled,
                                @Value("${traced.ops.mystery-kit-void.pace-ms:500}") long paceMs,
                                @Value("${traced.ops.mystery-kit-void.throttle-base-ms:2000}") long throttleBaseMs,
                                @Value("${traced.ops.mystery-kit-void.throttle-max-ms:60000}") long throttleMaxMs,
                                @Value("${traced.ops.mystery-kit-void.max-throttles:10}") int maxThrottles,
                                @Value("${traced.ops.mystery-kit-void.pending-wait-ms:60000}") long pendingWaitMs) {
        this.jdbc = jdbc;
        this.ledger = ledger;
        this.shopifyInventory = shopifyInventory;
        this.audit = audit;
        this.tx = new TransactionTemplate(txm);
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.mapper = mapper;
        this.enabled = enabled;
        this.paceMs = paceMs;
        this.throttleBaseMs = throttleBaseMs;
        this.throttleMaxMs = throttleMaxMs;
        this.maxThrottles = maxThrottles;
        this.pendingWaitMs = pendingWaitMs;
    }

    public boolean enabled() { return enabled; }

    void setSleeper(Sleeper s) { this.sleeper = s; }
    void setAfterPieceVoided(Consumer<String> hook) { this.afterPieceVoided = hook; }
    void setBatchSize(int n) { this.batchSize = n; }

    // ── Run control (the controller runs a step in the background: Phase 2 takes ~100 min) ──────────────────────

    /** Claims the single run slot; false when a step is already running. */
    boolean tryStart() { return running.compareAndSet(false, true); }

    /** Runs one step to its end in the calling thread, records its result, frees the slot. */
    void runClaimed(String step) {
        Map<String, Object> started = new LinkedHashMap<>();
        started.put("step", step);
        started.put("state", "running");
        started.put("startedAt", Instant.now().toString());
        lastResult = started;
        try {
            Map<String, Object> r = switch (step) {
                case "dry_run" -> dryRun();
                case "void"    -> voidPieces();
                case "push"    -> push();
                default -> throw new IllegalArgumentException("unknown step " + step);
            };
            r.put("startedAt", started.get("startedAt"));
            r.put("finishedAt", Instant.now().toString());
            lastResult = r;
        } catch (RuntimeException e) {
            log.error("{} step={} FAILED", LOG, step, e);
            Map<String, Object> f = new LinkedHashMap<>(started);
            f.put("state", "failed");
            f.put("error", e.getClass().getSimpleName() + ": " + e.getMessage());
            f.put("finishedAt", Instant.now().toString());
            lastResult = f;
        } finally {
            running.set(false);
        }
    }

    public Map<String, Object> status() {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("running", running.get());
        s.put("last", lastResult);
        return s;
    }

    // ── dry_run ─────────────────────────────────────────────────────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    public Map<String, Object> dryRun() {
        return TenantContext.runAs(TENANT_ID, () -> {
            List<Map<String, Object>> variants = variantRows();
            List<Map<String, Object>> perVariant = new ArrayList<>();
            int total = 0, totalSend = 0;
            for (Map<String, Object> v : variants) {
                UUID variantId = (UUID) v.get("variant_id");
                // One read-only transaction per variant (≤ 1,000 pieces), never one long prod transaction.
                Map<String, Object> row = tx.execute(st -> {
                    st.setRollbackOnly();
                    List<Map<String, Object>> pieces = jdbc.queryForList(
                        "SELECT p.id, p.short_code IS NULL AS untagged FROM pieces p " +
                        "WHERE p.tenant_id = ? AND p.variant_id = ? AND p.status = 'available' AND p.receipt_id = ? " +
                        "ORDER BY p.id", TENANT_ID, variantId, RECEIPT_ID);
                    Map<String, Integer> verdicts = new LinkedHashMap<>();
                    int untagged = 0;
                    for (Map<String, Object> p : pieces) {
                        if (Boolean.TRUE.equals(p.get("untagged"))) untagged++;
                        PieceShopifyRules.Verdict verdict =
                            PieceShopifyRules.countedAtMain(jdbc, TENANT_ID, (String) p.get("id"));
                        verdicts.merge(verdict.write() ? "send" : "skip:" + verdict.skipReason(), 1, Integer::sum);
                    }
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("product", v.get("product"));
                    r.put("variant", v.get("variant"));
                    r.put("variantId", variantId.toString());
                    r.put("inScope", pieces.size());
                    r.put("labelled", pieces.size() - untagged);
                    r.put("unlabelled", untagged);
                    r.put("verdicts", verdicts);
                    r.put("shopifyDelta", -verdicts.getOrDefault("send", 0));
                    return r;
                });
                total += (Integer) row.get("inScope");
                totalSend += ((Map<String, Integer>) row.get("verdicts")).getOrDefault("send", 0);
                perVariant.add(row);
                log.info("{} dry_run variant={} / {} inScope={} verdicts={}", LOG, row.get("product"),
                    row.get("variant"), row.get("inScope"), row.get("verdicts"));
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("step", "dry_run");
            out.put("state", "done");
            out.put("variants", perVariant);
            out.put("totalInScope", total);
            out.put("totalShopifyDelta", -totalSend);
            out.put("outOfScope", outOfScope());
            long counted = billingCount();
            out.put("billingCountNow", counted);
            out.put("billingCountAfter", counted - total);
            log.info("{} dry_run total inScope={} shopifyDelta={} billingNow={} billingAfter={}", LOG, total, -totalSend,
                counted, counted - total);
            return out;
        });
    }

    // ── void (Phase 1) ──────────────────────────────────────────────────────────────────────────────────────────

    public Map<String, Object> voidPieces() {
        return TenantContext.runAs(TENANT_ID, () -> {
            List<String[]> scope = tx.execute(st -> jdbc.query(SCOPE_SQL,
                (rs, i) -> new String[]{rs.getString(1), rs.getString(2)}, scopeArgs()));
            String metadata = metadata();
            Map<String, Integer> voidedByVariant = new LinkedHashMap<>();
            int skipped = 0;
            for (int from = 0; from < scope.size(); from += batchSize) {
                List<String[]> batch = scope.subList(from, Math.min(from + batchSize, scope.size()));
                Map<String, Integer> batchVoided = new LinkedHashMap<>();
                int[] batchSkipped = {0};
                tx.executeWithoutResult(st -> {
                    for (String[] piece : batch) {
                        if (voidOne(piece[0], metadata)) batchVoided.merge(piece[1], 1, Integer::sum);
                        else batchSkipped[0]++;
                    }
                });
                batchVoided.forEach((k, n) -> voidedByVariant.merge(k, n, Integer::sum));
                skipped += batchSkipped[0];
                log.info("{} void progress {}/{} (voided so far {}, skipped {})", LOG, Math.min(from + batchSize, scope.size()),
                    scope.size(), voidedByVariant.values().stream().mapToInt(Integer::intValue).sum(), skipped);
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("step", "void");
            out.put("state", "done");
            List<Map<String, Object>> perVariant = new ArrayList<>();
            for (Map<String, Object> v : variantRows()) {
                String id = v.get("variant_id").toString();
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("product", v.get("product"));
                r.put("variant", v.get("variant"));
                r.put("variantId", id);
                r.put("voidedThisRun", voidedByVariant.getOrDefault(id, 0));
                r.putAll(variantState(UUID.fromString(id)));
                perVariant.add(r);
            }
            out.put("variants", perVariant);
            out.put("voidedThisRun", voidedByVariant.values().stream().mapToInt(Integer::intValue).sum());
            out.put("skippedNoLongerAvailable", skipped);
            out.put("billingCount", billingCount());
            log.info("{} void done voided={} skipped={} billingCount={}", LOG, out.get("voidedThisRun"), skipped,
                out.get("billingCount"));
            return out;
        });
    }

    /** One piece, inside the batch transaction: lock, re-check, claim, transition, audit. false = skipped. */
    private boolean voidOne(String pieceId, String metadata) {
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT p.status::text AS status, p.receipt_id, v.product_id FROM pieces p " +
            "JOIN variants v ON v.id = p.variant_id AND v.tenant_id = p.tenant_id " +
            "WHERE p.id = ? AND p.tenant_id = ? FOR UPDATE OF p", pieceId, TENANT_ID);
        if (rows.isEmpty()) return false;
        Map<String, Object> r = rows.get(0);
        if (!"available".equals(r.get("status")) || !RECEIPT_ID.equals(r.get("receipt_id"))
                || !PRODUCT_IDS.contains((UUID) r.get("product_id"))) {
            return false;
        }
        // Claim-before-call in THIS transaction (the same key as the public void: the piece id). No push here.
        shopifyInventory.claimPieceDeparture(TENANT_ID, "void_correction", pieceId, pieceId);
        ledger.transition(pieceId, PieceStatus.AVAILABLE, PieceStatus.VOIDED, "voided", null,
            new TransitionContext(null, null, null, null, metadata));
        Map<String, Object> auditMeta = new LinkedHashMap<>();
        auditMeta.put("from", "available");
        auditMeta.put("to", "voided");
        auditMeta.put("reason", REASON);
        auditMeta.put("note", NOTE);
        auditMeta.put("actor", "ops");
        auditMeta.put("requested_by", "owner");
        auditMeta.put("runner", "mystery_kit_void");
        audit.record(null, "piece_void", "piece", pieceId, auditMeta);
        afterPieceVoided.accept(pieceId);
        return true;
    }

    // ── push (Phase 2) ──────────────────────────────────────────────────────────────────────────────────────────

    public Map<String, Object> push() {
        return TenantContext.runAs(TENANT_ID, () -> {
            List<Map<String, Object>> claims = tx.execute(st -> jdbc.queryForList(
                "SELECT sia.id, sia.trigger_id, sia.variant_id FROM shopify_inventory_adjustments sia " +
                "JOIN pieces p ON p.id = sia.trigger_id AND p.tenant_id = sia.tenant_id " +
                "JOIN variants v ON v.id = p.variant_id AND v.tenant_id = p.tenant_id " +
                "WHERE sia.tenant_id = ? AND sia.trigger_type = 'void_correction' AND sia.status = 'queued' " +
                "  AND p.status = 'voided' AND p.receipt_id = ? AND v.product_id IN " + PRODUCTS_SQL + " " +
                "ORDER BY sia.variant_id, sia.id",
                TENANT_ID, RECEIPT_ID, PRODUCT_IDS.get(0), PRODUCT_IDS.get(1), PRODUCT_IDS.get(2)));
            log.info("{} push start queued={}", LOG, claims.size());
            Map<String, Object> stop = null;
            int sent = 0;
            Map<String, Integer> perVariant = new LinkedHashMap<>();
            long lastSendAt = 0;
            try {
                for (Map<String, Object> c : claims) {
                    long wait = paceMs - (System.currentTimeMillis() - lastSendAt);
                    if (wait > 0) sleeper.sleep(wait);
                    lastSendAt = System.currentTimeMillis();
                    long claimId = ((Number) c.get("id")).longValue();
                    stop = sendOne(claimId);
                    if (stop != null) {
                        stop.put("pieceId", c.get("trigger_id"));
                        stop.put("variantId", c.get("variant_id").toString());
                        break;
                    }
                    sent++;
                    String variant = c.get("variant_id").toString();
                    int n = perVariant.merge(variant, 1, Integer::sum);
                    if (n % PROGRESS_EVERY == 0) {
                        log.info("{} push progress variant={} applied={} (total {}/{})", LOG, variant, n, sent, claims.size());
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                stop = new LinkedHashMap<>(Map.of("reason", "interrupted"));
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("step", "push");
            out.put("state", stop == null ? "done" : "stopped");
            out.put("queuedAtStart", claims.size());
            out.put("appliedThisRun", sent);
            if (stop != null) out.put("stoppedAt", stop);
            List<Map<String, Object>> states = new ArrayList<>();
            for (Map<String, Object> v : variantRows()) {
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("product", v.get("product"));
                r.put("variant", v.get("variant"));
                r.put("variantId", v.get("variant_id").toString());
                r.putAll(variantState((UUID) v.get("variant_id")));
                states.add(r);
            }
            out.put("variants", states);
            if (stop != null) log.warn("{} push STOPPED after {} applied: {}", LOG, sent, stop);
            else log.info("{} push done applied={}", LOG, sent);
            return out;
        });
    }

    /** Sends one claim through the existing sender. null = applied; otherwise why the whole run stops. */
    private Map<String, Object> sendOne(long claimId) throws InterruptedException {
        int throttles = 0;
        while (true) {
            try {
                // manual = true: a THROTTLED claim is 'failed' (definite, nothing applied) — re-sent here past the
                // sweep's attempt cap. Updates held (reconnect / inactive location) → 409 → stop.
                shopifyInventory.pushPieceClaimNow(TENANT_ID, claimId, true);
            } catch (ResponseStatusException e) {
                return stopInfo(claimId, "updates_held", e.getReason());
            }
            Map<String, Object> row = claimRow(claimId);
            String status = (String) row.get("status");
            if ("pending".equals(status)) {
                // Another sender (the sweep) holds it — wait for its outcome.
                long waited = 0;
                while ("pending".equals(status) && waited < pendingWaitMs) {
                    sleeper.sleep(1000);
                    waited += 1000;
                    row = claimRow(claimId);
                    status = (String) row.get("status");
                }
            }
            if ("applied".equals(status)) return null;
            String error = (String) row.get("error");
            if ("failed".equals(status) && isThrottled(error)) {
                throttles++;
                if (throttles > maxThrottles) return stopInfo(claimId, "throttled_too_long", error);
                long backoff = Math.min(throttleMaxMs, throttleBaseMs * (1L << Math.min(throttles - 1, 20)));
                log.warn("{} push THROTTLED claim={} — backing off {} ms (#{})", LOG, claimId, backoff, throttles);
                sleeper.sleep(backoff);
                continue;
            }
            return stopInfo(claimId, status, error);
        }
    }

    static boolean isThrottled(String error) {
        return error != null && (error.contains("THROTTLED") || error.contains("HTTP 429"));
    }

    private Map<String, Object> stopInfo(long claimId, String why, String error) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("claimId", claimId);
        m.put("reason", why);
        if (error != null) m.put("error", error);
        return m;
    }

    private Map<String, Object> claimRow(long claimId) {
        return tx.execute(st -> jdbc.queryForMap(
            "SELECT status, error, failure_class, skip_reason FROM shopify_inventory_adjustments " +
            "WHERE id = ? AND tenant_id = ?", claimId, TENANT_ID));
    }

    // ── shared reads ────────────────────────────────────────────────────────────────────────────────────────────

    private Object[] scopeArgs() {
        return new Object[]{TENANT_ID, PRODUCT_IDS.get(0), PRODUCT_IDS.get(1), PRODUCT_IDS.get(2), RECEIPT_ID};
    }

    private List<Map<String, Object>> variantRows() {
        return tx.execute(st -> jdbc.queryForList(
            "SELECT v.id AS variant_id, pr.title AS product, v.title AS variant FROM variants v " +
            "JOIN products pr ON pr.id = v.product_id AND pr.tenant_id = v.tenant_id " +
            "WHERE v.tenant_id = ? AND v.product_id IN " + PRODUCTS_SQL + " ORDER BY pr.title, v.title, v.id",
            TENANT_ID, PRODUCT_IDS.get(0), PRODUCT_IDS.get(1), PRODUCT_IDS.get(2)));
    }

    /** Pieces of the variant from the receipt by status, and their void_correction claims by status. */
    private Map<String, Object> variantState(UUID variantId) {
        return tx.execute(st -> {
            Map<String, Object> m = new LinkedHashMap<>();
            Map<String, Object> pieces = new LinkedHashMap<>();
            jdbc.query("SELECT status::text, count(*) FROM pieces WHERE tenant_id = ? AND variant_id = ? " +
                "AND receipt_id = ? GROUP BY 1 ORDER BY 1",
                rs -> { pieces.put(rs.getString(1), rs.getLong(2)); }, TENANT_ID, variantId, RECEIPT_ID);
            Map<String, Object> claims = new LinkedHashMap<>();
            jdbc.query("SELECT sia.status || COALESCE(':' || sia.skip_reason, ''), count(*) " +
                "FROM shopify_inventory_adjustments sia JOIN pieces p ON p.id = sia.trigger_id AND p.tenant_id = sia.tenant_id " +
                "WHERE sia.tenant_id = ? AND sia.trigger_type = 'void_correction' AND p.variant_id = ? AND p.receipt_id = ? " +
                "GROUP BY 1 ORDER BY 1",
                rs -> { claims.put(rs.getString(1), rs.getLong(2)); }, TENANT_ID, variantId, RECEIPT_ID);
            m.put("pieces", pieces);
            m.put("voidClaims", claims);
            return m;
        });
    }

    /** Pieces of the 3 products this runner will NOT touch, by reason (shown in the dry run). */
    private Map<String, Object> outOfScope() {
        return tx.execute(st -> {
            Map<String, Object> m = new LinkedHashMap<>();
            jdbc.query(
                "SELECT CASE WHEN p.receipt_id IS DISTINCT FROM ? THEN 'other_receipt' ELSE 'status_' || p.status::text END, " +
                "       count(*) FROM pieces p JOIN variants v ON v.id = p.variant_id AND v.tenant_id = p.tenant_id " +
                "WHERE p.tenant_id = ? AND v.product_id IN " + PRODUCTS_SQL + " " +
                "  AND NOT (p.status = 'available' AND p.receipt_id = ?) GROUP BY 1 ORDER BY 1",
                rs -> { m.put(rs.getString(1), rs.getLong(2)); },
                RECEIPT_ID, TENANT_ID, PRODUCT_IDS.get(0), PRODUCT_IDS.get(1), PRODUCT_IDS.get(2), RECEIPT_ID);
            return m;
        });
    }

    private long billingCount() {
        return tx.execute(st -> PlanUsage.count(jdbc, TENANT_ID, PlanUsage.PIECES));
    }

    private String metadata() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("reason", REASON);
        m.put("note", NOTE);
        m.put("actor", "ops");
        m.put("requested_by", "owner");
        m.put("runner", "mystery_kit_void");
        try {
            return mapper.writeValueAsString(m);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
