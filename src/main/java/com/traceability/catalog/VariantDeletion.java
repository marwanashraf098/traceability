package com.traceability.catalog;

import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.inventory.IncrementRecoveryRules;
import com.traceability.tenancy.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Deleted Shopify variants, Part B (approved 2026-12-08; built 2026-12-10, V293) — THE writer of
 * {@code variants.shopify_deleted_at / _source / _checked_at} and of the {@code variant_deleted} failure class.
 *
 * <p>The evidence rule: a variant is marked deleted only when a candidate signal points at it AND a GraphQL
 * {@code nodes(ids:)} read answers null for it ({@link ShopifyGateway#missingVariantNodes}); a later read that returns
 * the node clears the mark. Never mark from a payload alone (REST payloads can be truncated; GraphQL-shaped
 * {@code products.raw} can't be read for absent variants). Candidates come from {@link Source}: products/update (a
 * variant missing from the payload), products/delete (every variant of the product), the catalog import (a variant the
 * import no longer returns), a failed stock update "product was deleted" ({@code VariantDeletionSweepJob}), and the
 * one-off backfill ({@code OpsVariantDeletionController}).</p>
 *
 * <p>Marking is metadata only: no piece moves, no Shopify write. In the same transaction, failed definite
 * (never_sent / rejected) claims on a marked variant become {@code failure_class 'variant_deleted'} with no next
 * attempt — never retried, never in the generic sync-failed alerts; the {@code shopify_variant_deleted} alert names
 * the variant instead. An ambiguous claim is left as it is (it may have landed). A cleared mark gives those claims
 * back to the normal retry (never_sent, retried now while attempts are left).</p>
 *
 * <p>Caller: any tenant context (this sets its own); NO transaction open — the Shopify read happens here.</p>
 */
@Service
public class VariantDeletion {

    private static final Logger log = LoggerFactory.getLogger(VariantDeletion.class);

    public enum Source {
        WEBHOOK("webhook"), PRODUCTS_DELETE("products_delete"), IMPORT("import"), PUSH_ERROR("push_error"),
        BACKFILL("backfill");
        public final String db;
        Source(String db) { this.db = db; }
    }

    /** Statuses of a piece Traced still holds or expects back — a deleted variant with one stays visible (badged). */
    public static final String CUSTODY_STATUSES_SQL =
        "('available', 'out_on_transfer', 'reserved', 'packed', 'awaiting_pickup', 'return_pending_inspection', " +
        "'damaged', 'on_hold', 'plan_held', 'return_in_transit')";

    /** "Deleted in Shopify" (alias {@code v}). */
    public static String deletedSql(String v) {
        return "(" + v + ".shopify_deleted_at IS NOT NULL)";
    }

    /** Pieces in custody on the variant (alias {@code v}). */
    public static String hasCustodySql(String v) {
        return "EXISTS (SELECT 1 FROM pieces dp WHERE dp.variant_id = " + v + ".id AND dp.tenant_id = " + v + ".tenant_id " +
               "AND dp.status::text IN " + CUSTODY_STATUSES_SQL + ")";
    }

    /**
     * THE hide rule (alias {@code v}): deleted in Shopify and no piece in custody — left out of every picker
     * (receiving, catalog, stock list, Lookup, transfers, stock-take scope, bazar, label codes, portal exchanges).
     * Use as {@code AND NOT <hiddenSql>}.
     */
    public static String hiddenSql(String v) {
        return "(" + deletedSql(v) + " AND NOT " + hasCustodySql(v) + ")";
    }

    /** 409 code for receiving / labels / transfer adds onto a deleted variant. */
    public static final String BLOCKED_CODE = "VARIANT_DELETED_IN_SHOPIFY";
    public static final String BLOCKED_EN =
        "This variant was deleted in Shopify. Use the live variant instead, or move its pieces to it.";
    public static final String BLOCKED_AR =
        "تم حذف هذا النوع في شوبيفاي. استخدم النوع الموجود بدلاً منه، أو انقل قطعه إليه.";

    /**
     * Refuses (409 VARIANT_DELETED_IN_SHOPIFY) when any of these variants is marked deleted in Shopify. Runs on the
     * caller's connection and transaction (tenant context set by the caller).
     */
    public static void requireNotDeleted(JdbcTemplate jdbc, UUID tenantId, Collection<UUID> variantIds) {
        if (variantIds == null || variantIds.isEmpty()) return;
        Boolean any = jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM variants v WHERE v.tenant_id = ? AND v.id = ANY(?) AND v.shopify_deleted_at IS NOT NULL)",
            Boolean.class, tenantId, variantIds.toArray(new UUID[0]));
        if (Boolean.TRUE.equals(any)) throw new VariantDeletedException();
    }

    /** Re-check throttle for the push-error sweep (a variant still present is read again only after this). */
    public static final int RECHECK_HOURS = 24;

    public record Outcome(int checked, List<UUID> marked, List<UUID> cleared, List<UUID> deleted, List<UUID> present,
                          String error) {
        static Outcome failed(int checked, String error) {
            return new Outcome(checked, List.of(), List.of(), List.of(), List.of(), error);
        }
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ShopifyGateway shopify;
    private final ShopifyTokenProvider tokens;

    public VariantDeletion(JdbcTemplate jdbc, PlatformTransactionManager txm, ShopifyGateway shopify,
                           ShopifyTokenProvider tokens) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txm);
        this.shopify = shopify;
        this.tokens = tokens;
    }

    private record Candidate(UUID id, String gid, boolean marked) {}

    /**
     * Confirm (or clear) these candidates against Shopify and, when {@code apply}, write the result. Only Shopify
     * variants (a {@code gid://shopify/ProductVariant/} external id) of {@code storeId} are read; the rest are ignored.
     * A failed token or read changes nothing (Outcome.error). Never throws for a Shopify problem.
     */
    public Outcome check(UUID tenantId, UUID storeId, Collection<UUID> candidateIds, Source source, boolean apply) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("VariantDeletion.check must run with no transaction open (Shopify read)");
        }
        if (candidateIds == null || candidateIds.isEmpty()) return Outcome.failed(0, null);
        UUID[] ids = new LinkedHashSet<>(candidateIds).toArray(new UUID[0]);
        Map<String, Object> store = TenantContext.runAs(tenantId, () -> tx.execute(s -> jdbc.query(
            "SELECT shop_domain, status::text AS status FROM stores WHERE id = ? AND tenant_id = ?",
            rs -> rs.next() ? Map.<String, Object>of("shop", rs.getString(1), "status", rs.getString(2)) : null,
            storeId, tenantId)));
        if (store == null || "disconnected".equals(store.get("status"))) return Outcome.failed(0, "store_not_connected");
        List<Candidate> cands = TenantContext.runAs(tenantId, () -> tx.execute(s -> jdbc.query(
            "SELECT v.id, v.external_id, v.shopify_deleted_at IS NOT NULL AS marked FROM variants v " +
            "JOIN products p ON p.id = v.product_id AND p.tenant_id = v.tenant_id " +
            "WHERE v.tenant_id = ? AND p.store_id = ? AND v.id = ANY(?) " +
            "  AND v.external_id LIKE 'gid://shopify/ProductVariant/%' ORDER BY v.id",
            (rs, i) -> new Candidate(rs.getObject(1, UUID.class), rs.getString(2), rs.getBoolean(3)),
            tenantId, storeId, ids)));
        if (cands == null || cands.isEmpty()) return Outcome.failed(0, null);

        Set<String> missing;
        try {
            String token = TenantContext.runAs(tenantId, () -> tokens.getValidToken(storeId));
            missing = shopify.missingVariantNodes((String) store.get("shop"), token,
                cands.stream().map(Candidate::gid).toList());
        } catch (RuntimeException e) {
            log.warn("Variant deletion check not done tenant={} source={} candidates={}: {}", tenantId, source.db,
                cands.size(), e.getClass().getSimpleName());
            return Outcome.failed(cands.size(), e.getClass().getSimpleName());
        }
        List<UUID> deleted = new ArrayList<>(), present = new ArrayList<>();
        for (Candidate c : cands) (missing.contains(c.gid()) ? deleted : present).add(c.id());
        if (!apply) {
            List<UUID> wouldMark = cands.stream().filter(c -> !c.marked() && missing.contains(c.gid())).map(Candidate::id).toList();
            List<UUID> wouldClear = cands.stream().filter(c -> c.marked() && !missing.contains(c.gid())).map(Candidate::id).toList();
            return new Outcome(cands.size(), wouldMark, wouldClear, deleted, present, null);
        }
        Outcome out = TenantContext.runAs(tenantId, () -> tx.execute(s -> write(tenantId, deleted, present, source)));
        if (!out.marked().isEmpty() || !out.cleared().isEmpty()) {
            log.info("Variant deletion tenant={} source={} checked={} marked={} cleared={}", tenantId, source.db,
                cands.size(), out.marked().size(), out.cleared().size());
        }
        return new Outcome(cands.size(), out.marked(), out.cleared(), deleted, present, null);
    }

    private Outcome write(UUID tenantId, List<UUID> deleted, List<UUID> present, Source source) {
        TenantContext.require();
        UUID[] del = deleted.toArray(new UUID[0]), pres = present.toArray(new UUID[0]);
        List<UUID> marked = jdbc.queryForList(
            "UPDATE variants SET shopify_deleted_at = now(), shopify_deleted_source = ?, shopify_deleted_checked_at = now() " +
            "WHERE tenant_id = ? AND id = ANY(?) AND shopify_deleted_at IS NULL RETURNING id",
            UUID.class, source.db, tenantId, del);
        List<UUID> cleared = jdbc.queryForList(
            "UPDATE variants SET shopify_deleted_at = NULL, shopify_deleted_source = NULL, shopify_deleted_checked_at = now() " +
            "WHERE tenant_id = ? AND id = ANY(?) AND shopify_deleted_at IS NOT NULL RETURNING id",
            UUID.class, tenantId, pres);
        jdbc.update("UPDATE variants SET shopify_deleted_checked_at = now() WHERE tenant_id = ? AND (id = ANY(?) OR id = ANY(?))",
            tenantId, del, pres);
        // Every failed definite claim on a deleted variant (newly marked or not): no retry, its own alert.
        jdbc.update(
            "UPDATE shopify_inventory_adjustments SET failure_class = 'variant_deleted', next_attempt_at = NULL " +
            "WHERE tenant_id = ? AND variant_id = ANY(?) AND status = 'failed' " +
            "  AND COALESCE(failure_class, 'never_sent') IN ('never_sent', 'rejected')", tenantId, del);
        // A variant that came back: its claims go back to the normal retry.
        if (!cleared.isEmpty()) {
            jdbc.update(
                "UPDATE shopify_inventory_adjustments SET failure_class = 'never_sent', " +
                "  next_attempt_at = CASE WHEN attempt_count < " + IncrementRecoveryRules.MAX_ATTEMPTS + " THEN now() END " +
                "WHERE tenant_id = ? AND variant_id = ANY(?) AND status = 'failed' AND failure_class = 'variant_deleted'",
                tenantId, cleared.toArray(new UUID[0]));
        }
        return new Outcome(deleted.size() + present.size(), marked, cleared, deleted, present, null);
    }

    // ── candidates ────────────────────────────────────────────────────────────────────────────────────────────────

    /** products/update: variants of the product missing from the payload, plus marked ones the payload names again. */
    public List<UUID> webhookCandidates(UUID tenantId, UUID storeId, String productGid, Collection<String> payloadVariantGids) {
        return TenantContext.runAs(tenantId, () -> tx.execute(s -> jdbc.queryForList(
            "SELECT v.id FROM variants v JOIN products p ON p.id = v.product_id AND p.tenant_id = v.tenant_id " +
            "WHERE v.tenant_id = ? AND p.store_id = ? AND p.external_id = ? " +
            "  AND (NOT (v.external_id = ANY(?)) OR v.shopify_deleted_at IS NOT NULL) ORDER BY v.id",
            UUID.class, tenantId, storeId, productGid, payloadVariantGids.toArray(new String[0]))));
    }

    /** products/delete: every variant of the product. */
    public List<UUID> productCandidates(UUID tenantId, UUID storeId, String productGid) {
        return TenantContext.runAs(tenantId, () -> tx.execute(s -> jdbc.queryForList(
            "SELECT v.id FROM variants v JOIN products p ON p.id = v.product_id AND p.tenant_id = v.tenant_id " +
            "WHERE v.tenant_id = ? AND p.store_id = ? AND p.external_id = ? ORDER BY v.id",
            UUID.class, tenantId, storeId, productGid)));
    }

    /** Catalog import: the store's variants the import didn't return, plus marked ones it did return. */
    public List<UUID> importCandidates(UUID tenantId, UUID storeId, Collection<String> importedVariantGids) {
        return TenantContext.runAs(tenantId, () -> tx.execute(s -> jdbc.queryForList(
            "SELECT v.id FROM variants v JOIN products p ON p.id = v.product_id AND p.tenant_id = v.tenant_id " +
            "WHERE v.tenant_id = ? AND p.store_id = ? AND v.external_id LIKE 'gid://shopify/ProductVariant/%' " +
            "  AND ((NOT (v.external_id = ANY(?)) AND v.shopify_deleted_at IS NULL) " +
            "       OR (v.external_id = ANY(?) AND v.shopify_deleted_at IS NOT NULL)) ORDER BY v.id",
            UUID.class, tenantId, storeId, importedVariantGids.toArray(new String[0]),
            importedVariantGids.toArray(new String[0]))));
    }

    /** A stock update failed "product was deleted" on a variant not marked yet (not re-read within RECHECK_HOURS). */
    static final String PUSH_ERROR_CANDIDATES_SQL =
        "SELECT DISTINCT p.store_id, v.id FROM shopify_inventory_adjustments sia " +
        "JOIN variants v ON v.id = sia.variant_id AND v.tenant_id = sia.tenant_id " +
        "JOIN products p ON p.id = v.product_id AND p.tenant_id = v.tenant_id " +
        "WHERE sia.tenant_id = ? AND sia.error ILIKE '%product was deleted%' AND v.shopify_deleted_at IS NULL " +
        "  AND (v.shopify_deleted_checked_at IS NULL OR v.shopify_deleted_checked_at < now() - interval '" + RECHECK_HOURS + " hours') " +
        "ORDER BY p.store_id, v.id";

    /**
     * Backfill candidates: a "was deleted" failure, a variant missing from its product's REST-shaped stored payload
     * (numeric variant ids — a GraphQL-shaped raw can't be read this way), and every variant already marked.
     */
    static final String BACKFILL_CANDIDATES_SQL =
        "SELECT DISTINCT p.store_id, v.id FROM variants v " +
        "JOIN products p ON p.id = v.product_id AND p.tenant_id = v.tenant_id " +
        "JOIN stores st ON st.id = p.store_id AND st.tenant_id = p.tenant_id AND st.status <> 'disconnected' " +
        "WHERE v.tenant_id = ? AND v.external_id LIKE 'gid://shopify/ProductVariant/%' " +
        "  AND (v.shopify_deleted_at IS NOT NULL " +
        "       OR EXISTS (SELECT 1 FROM shopify_inventory_adjustments sia WHERE sia.tenant_id = v.tenant_id " +
        "                  AND sia.variant_id = v.id AND sia.error ILIKE '%product was deleted%') " +
        "       OR (jsonb_typeof(p.raw->'variants'->0->'id') = 'number' " +
        "           AND NOT EXISTS (SELECT 1 FROM jsonb_array_elements(p.raw->'variants') x " +
        "                           WHERE x->>'id' = split_part(v.external_id, '/', 5)))) " +
        "ORDER BY p.store_id, v.id";

    /** Store → candidate variant ids from one of the candidate queries, under the tenant. */
    Map<UUID, List<UUID>> candidatesByStore(UUID tenantId, String sql) {
        Map<UUID, List<UUID>> out = new LinkedHashMap<>();
        TenantContext.runAs(tenantId, () -> tx.execute(s -> {
            jdbc.query(sql, rs -> {
                out.computeIfAbsent(rs.getObject(1, UUID.class), k -> new ArrayList<>()).add(rs.getObject(2, UUID.class));
            }, tenantId);
            return null;
        }));
        return out;
    }

    /** Push-error sweep for one tenant (VariantDeletionSweepJob). */
    public int sweepPushErrors(UUID tenantId) {
        int marked = 0;
        for (Map.Entry<UUID, List<UUID>> e : candidatesByStore(tenantId, PUSH_ERROR_CANDIDATES_SQL).entrySet()) {
            marked += check(tenantId, e.getKey(), e.getValue(), Source.PUSH_ERROR, true).marked().size();
        }
        return marked;
    }

    /** A variant named in a backfill report: what it is and how many pieces Traced holds on it. */
    public record Described(UUID variantId, String productTitle, String variantTitle, String sku, String externalId,
                            int piecesInCustody, String deletedSource) {}

    public List<Described> describe(UUID tenantId, Collection<UUID> ids) {
        if (ids.isEmpty()) return List.of();
        return TenantContext.runAs(tenantId, () -> tx.execute(s -> jdbc.query(
            "SELECT v.id, p.title, v.title, v.sku, v.external_id, v.shopify_deleted_source, " +
            "       (SELECT count(*) FROM pieces dp WHERE dp.variant_id = v.id AND dp.tenant_id = v.tenant_id " +
            "          AND dp.status::text IN " + CUSTODY_STATUSES_SQL + ") AS custody " +
            "FROM variants v JOIN products p ON p.id = v.product_id AND p.tenant_id = v.tenant_id " +
            "WHERE v.tenant_id = ? AND v.id = ANY(?) ORDER BY p.title, v.title, v.id",
            (rs, i) -> new Described(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4),
                rs.getString(5), rs.getInt(7), rs.getString(6)),
            tenantId, ids.toArray(new UUID[0]))));
    }

    /** One-off backfill for one tenant — dry run unless apply. */
    public List<Outcome> backfill(UUID tenantId, boolean apply) {
        List<Outcome> out = new ArrayList<>();
        for (Map.Entry<UUID, List<UUID>> e : candidatesByStore(tenantId, BACKFILL_CANDIDATES_SQL).entrySet()) {
            out.add(check(tenantId, e.getKey(), e.getValue(), Source.BACKFILL, apply));
        }
        return out;
    }
}
