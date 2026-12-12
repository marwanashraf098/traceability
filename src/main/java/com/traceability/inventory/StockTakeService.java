package com.traceability.inventory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.tenancy.TenantContext;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * FR-21: Stock Taking — session open + full-population snapshot.
 *
 * Mirrors the receiving-session shape (ReceivingService / receipts). Truth stays in
 * piece_events via InventoryLedger.transition() — these tables track the count session
 * itself, never piece state directly.
 *
 * Design-gate Fork 1 (spec): single fulfillment location, MVP. Fork 2: the snapshot
 * freezes the FULL piece population in scope at open — every status, not just
 * available/damaged — because reconciliation (Step 4) needs to show committed/gone
 * pieces too, not just write-off candidates.
 */
@Service
public class StockTakeService {

    private static final Set<String> SCOPE_TYPES = Set.of("all", "variant_subset");

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public StockTakeService(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    // ── Open + snapshot ──────────────────────────────────────────────────────

    @Transactional
    public Map<String, Object> openSession(String scopeType, List<UUID> variantIds,
                                            UUID requestedLocationId, String note,
                                            UUID actorUserId) {
        UUID tenantId = TenantContext.require();

        if (!SCOPE_TYPES.contains(scopeType)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "scope_type must be 'all' or 'variant_subset'");
        }
        boolean variantSubset = "variant_subset".equals(scopeType);
        if (variantSubset && (variantIds == null || variantIds.isEmpty())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "variantIds is required when scopeType is 'variant_subset'");
        }

        UUID locationId = resolveFulfillmentLocation(tenantId, requestedLocationId);
        // Flexible labeling slice 7: with the switch on, untagged pieces are counted per variant
        // (StockTakeUntagged); with it off a stock take still refuses to run over them.
        if (!com.traceability.labels.FlexibleLabeling.enabled(jdbc, tenantId)) {
            refuseUntaggedInScope(jdbc, tenantId, locationId, variantSubset ? variantIds : null);
        }

        UUID sessionId = UUID.randomUUID();
        jdbc.update(
            "INSERT INTO stock_take_sessions " +
            "(id, tenant_id, status, scope_type, location_id, opened_by, note) " +
            "VALUES (?, ?, 'open', ?, ?, ?, ?)",
            sessionId, tenantId, scopeType, locationId, actorUserId, note);

        if (variantSubset) {
            for (UUID variantId : variantIds) {
                jdbc.update(
                    "INSERT INTO stock_take_scope_variants (session_id, variant_id, tenant_id) " +
                    "VALUES (?, ?, ?)",
                    sessionId, variantId, tenantId);
            }
        }

        int snapshotted = snapshotExpectedPopulation(sessionId, tenantId, locationId,
                                                       variantSubset, variantIds);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sessionId", sessionId);
        out.put("locationId", locationId);
        out.put("scopeType", scopeType);
        out.put("piecesSnapshotted", snapshotted);
        // 123ru7v3w65: open transfers into / out of the location with in-scope pieces — information only.
        List<Map<String, Object>> openTransfers =
            StockTakeOutOfScope.openTransfers(jdbc, tenantId, locationId, variantSubset ? variantIds : null);
        if (!openTransfers.isEmpty()) out.put("openTransfers", openTransfers);
        return out;
    }

    /**
     * 123ru7v3w65: the open-time warning BEFORE a stock take is opened — open transfers into / out of the (fulfillment)
     * location with pieces in the chosen scope (variantIds null / empty = every variant). Read-only, never refuses.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> previewOpenTransfers(List<UUID> variantIds, UUID requestedLocationId) {
        UUID tenantId = TenantContext.require();
        UUID locationId = resolveFulfillmentLocation(tenantId, requestedLocationId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("locationId", locationId);
        out.put("openTransfers", StockTakeOutOfScope.openTransfers(jdbc, tenantId, locationId,
            variantIds == null || variantIds.isEmpty() ? null : variantIds));
        return out;
    }

    /**
     * Statuses of a piece that is physically in the warehouse — the only pieces a count can expect
     * on the shelf (Marawan, 2026-10-01; was every status under Fork 2). current_location_id is not
     * cleared when a piece ships, so without this a count expected delivered / with_courier / lost /
     * destroyed pieces too. Applies to sessions opened from now on; existing snapshots are kept.
     * DemoSeeder.snapshotAllPiecesAtLocation mirrors this list.
     * <p>
     * Not {@link LocationOccupancy} (the "is it at this location" rule): a count does not expect transferred_out or
     * out_on_transfer pieces. The difference is known and intended (2026-12-12) — change neither to match the other.
     */
    public static final String PHYSICALLY_PRESENT_STATUSES_SQL =
        "('available', 'damaged', 'on_hold', 'reserved', 'packed', 'awaiting_pickup', 'return_pending_inspection', " +
        // Kashier S7b: a plan-held piece is on the shelf (put aside, not shipped) — a count expects it, and can write
        // it off as lost (plan_held → lost, no Shopify write).
        "'plan_held')";

    /**
     * Flexible labeling slice 2 — with the switch OFF a stock take never runs over UNTAGGED pieces:
     * they can't be scanned, so every one would be written off as lost. Refuses (409
     * STOCK_TAKE_UNTAGGED_IN_SCOPE, naming the location and the count) when any physically present
     * untagged piece is at the location, within the variant subset when there is one ({@code variantIds}
     * null = every variant). Called at open AND at finalize (untagged stock may arrive while a session is
     * open). Slice 7: with the switch ON they are counted instead and this is not called.
     */
    static void refuseUntaggedInScope(JdbcTemplate jdbc, UUID tenantId, UUID locationId, List<UUID> variantIds) {
        Integer n = jdbc.queryForObject(
            "SELECT count(*)::int FROM pieces p " +
            "WHERE p.tenant_id = ? AND p.current_location_id = ? AND " + UntaggedPieces.untaggedSql("p") +
            "  AND p.status::text IN " + PHYSICALLY_PRESENT_STATUSES_SQL +
            (variantIds == null ? "" : " AND p.variant_id = ANY(?::uuid[])"),
            Integer.class,
            variantIds == null ? new Object[] { tenantId, locationId }
                               : new Object[] { tenantId, locationId, variantIds.toArray(new UUID[0]) });
        if (n != null && n > 0) {
            String name = jdbc.queryForList("SELECT name FROM locations WHERE id = ? AND tenant_id = ?",
                String.class, locationId, tenantId).stream().findFirst().orElse(null);
            throw com.traceability.labels.UntaggedException.stockTakeUntagged(name, n);
        }
    }

    /**
     * One batched INSERT ... SELECT — the pieces physically present at the resolved location
     * ({@link #PHYSICALLY_PRESENT_STATUSES_SQL}), each with its status at open. Committed pieces
     * are counted-if-scanned; only free stock is ever written off at finalize.
     */
    private int snapshotExpectedPopulation(UUID sessionId, UUID tenantId, UUID locationId,
                                            boolean variantSubset, List<UUID> variantIds) {
        if (variantSubset) {
            UUID[] variantArray = variantIds.toArray(new UUID[0]);
            return jdbc.update(con -> {
                var ps = con.prepareStatement(
                    "INSERT INTO stock_take_expected " +
                    "(tenant_id, session_id, piece_id, variant_id, status_at_open, untagged_at_open) " +
                    "SELECT ?, ?, p.id, p.variant_id, p.status::text, " + UntaggedPieces.untaggedSql("p") + " " +
                    "FROM pieces p " +
                    "WHERE p.tenant_id = ? AND p.current_location_id = ? AND p.variant_id = ANY(?) " +
                    "  AND p.status::text IN " + PHYSICALLY_PRESENT_STATUSES_SQL);
                ps.setObject(1, tenantId);
                ps.setObject(2, sessionId);
                ps.setObject(3, tenantId);
                ps.setObject(4, locationId);
                ps.setArray(5, con.createArrayOf("uuid", variantArray));
                return ps;
            });
        }
        return jdbc.update(
            "INSERT INTO stock_take_expected " +
            "(tenant_id, session_id, piece_id, variant_id, status_at_open, untagged_at_open) " +
            "SELECT ?, ?, p.id, p.variant_id, p.status::text, " + UntaggedPieces.untaggedSql("p") + " " +
            "FROM pieces p " +
            "WHERE p.tenant_id = ? AND p.current_location_id = ? " +
            "  AND p.status::text IN " + PHYSICALLY_PRESENT_STATUSES_SQL,
            tenantId, sessionId, tenantId, locationId);
    }

    /**
     * Stock takes are scoped to the tenant's single fulfillment location (Fork 1, MVP).
     * V61 enforces exactly one is_fulfillment=true location per tenant, so this always
     * resolves to a specific row (or 422 if none is configured yet). A caller-supplied
     * locationId must match it — this isn't a free-form location picker.
     */
    private UUID resolveFulfillmentLocation(UUID tenantId, UUID requestedLocationId) {
        UUID fulfillmentLocationId = jdbc.query(
            "SELECT id FROM locations WHERE tenant_id = ? AND is_fulfillment = true",
            rs -> rs.next() ? rs.getObject("id", UUID.class) : null,
            tenantId);
        if (fulfillmentLocationId == null) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                "Tenant has no fulfillment location configured");
        }
        if (requestedLocationId != null && !requestedLocationId.equals(fulfillmentLocationId)) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                "Stock takes are scoped to the tenant's single fulfillment location");
        }
        return fulfillmentLocationId;
    }

    // ── Scan (blind, idempotent) ─────────────────────────────────────────────

    private static final Set<String> CONDITIONS = Set.of("good", "damaged");

    /**
     * Resolve barcode -> piece (tenant-scoped only — same query shape as LookupService:
     * barcode OR id OR short_code, AND tenant_id). Insert stock_take_scans; a re-scan of
     * the same (session, piece) is a no-op via the partial unique index. Classification
     * is always recomputed fresh from current live state, even on a re-scan.
     *
     * Barcode resolution is tenant-scoped by construction — under RLS (app_user, no
     * BYPASSRLS) a piece belonging to another tenant is invisible to this query exactly
     * like a barcode that was never issued at all, so "cross-tenant" and "genuinely
     * unknown" are indistinguishable to this code and MUST be handled identically:
     * logged as an unknown scan (raw_barcode, piece_id NULL), never an error, and never
     * any hint of what tenant B's piece actually is. That IS the non-leak guarantee —
     * there is no separate bypass check to leak through.
     */
    @Transactional
    public Map<String, Object> scan(UUID sessionId, String barcode, String condition, UUID actorUserId) {
        return scan(sessionId, barcode, condition, actorUserId, false);
    }

    /**
     * Q1b: {@code viaPhone} — verified server-side by the caller (PhoneScanSource) — records the
     * scan's device ('phone' / 'hardware', V141). A re-scan of a counted piece keeps the first
     * scan's row, device included. The response carries {@code scanDevice} for the new row (the
     * recorded one on a re-scan).
     */
    @Transactional
    public Map<String, Object> scan(UUID sessionId, String barcode, String condition, UUID actorUserId,
                                    boolean viaPhone) {
        UUID tenantId = TenantContext.require();
        String device = viaPhone ? "phone" : "hardware";
        SessionRow session = requireOpenSession(sessionId, tenantId);

        if (barcode == null || barcode.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "barcode is required");
        }
        if (!CONDITIONS.contains(condition)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "condition must be 'good' or 'damaged'");
        }

        // Warehouse places S5: with places, a shelf / box sticker sets the place being counted — not a piece scan,
        // nothing is recorded or counted. Without places — or at a location not set up for them (rollout) — a sticker
        // stays an unknown scan, exactly as before.
        boolean places = com.traceability.places.Places.setUp(jdbc, tenantId, session.locationId());
        String sticker = places ? ScanInputNormalizer.normalizePlace(barcode) : null;
        if (sticker != null) {
            return com.traceability.places.StockTakePlaces.setCountingPlace(jdbc, tenantId, sessionId,
                session.locationId(), sticker, barcode);
        }

        // Normalized for the lookup only (ScanInputNormalizer); an unknown scan stores the raw value.
        String lookup = ScanInputNormalizer.normalizePiece(barcode);
        record PieceRow(String id, String status, boolean untagged) {}
        PieceRow piece = jdbc.query(
            "SELECT id, status::text AS status, short_code IS NULL AS untagged FROM pieces " +
            "WHERE (barcode = ? OR id = ? OR short_code = ?) AND tenant_id = ?",
            rs -> rs.next() ? new PieceRow(rs.getString("id"), rs.getString("status"), rs.getBoolean("untagged")) : null,
            lookup, lookup, lookup, tenantId);
        // Flexible labeling: an untagged piece (only matchable by its typed internal code) is never
        // scanned — slice 7 counts untagged pieces per variant instead (switch off: refused at open/finalize).
        if (piece != null && piece.untagged()) throw com.traceability.labels.UntaggedException.piece();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sessionId", sessionId);
        out.put("barcode", barcode);

        // Flexible labeling: a printed label nobody has tagged a piece with yet — not an unknown scan.
        var unusedLabel = piece == null ? com.traceability.labels.UnusedLabels.find(jdbc, tenantId, lookup)
            : java.util.Optional.<com.traceability.labels.UnusedLabels.Unused>empty();
        if (unusedLabel.isPresent()) {
            throw com.traceability.labels.UnusedLabels.notUsedYet(unusedLabel.get());
        }
        if (piece == null) {
            jdbc.update(
                "INSERT INTO stock_take_scans " +
                "(id, tenant_id, session_id, piece_id, raw_barcode, scanned_condition, source, actor_user_id, scan_device) " +
                "VALUES (gen_random_uuid(), ?, ?, NULL, ?, ?, 'scan', ?, ?)",
                tenantId, sessionId, barcode, condition, actorUserId, device);
            out.put("scanDevice", device);
            out.put("pieceId", null);
            out.put("classification", "unknown");
            return out;
        }

        // Idempotent: ON CONFLICT target matches the partial unique index exactly
        // (session_id, piece_id) WHERE piece_id IS NOT NULL. First scan wins; a re-scan
        // does not overwrite the recorded condition, but classification below is always
        // computed fresh against current live state.
        int inserted = jdbc.update(
            "INSERT INTO stock_take_scans " +
            "(id, tenant_id, session_id, piece_id, scanned_condition, source, actor_user_id, scan_device) " +
            "VALUES (gen_random_uuid(), ?, ?, ?, ?, 'scan', ?, ?) " +
            "ON CONFLICT (session_id, piece_id) WHERE piece_id IS NOT NULL DO NOTHING",
            tenantId, sessionId, piece.id(), condition, actorUserId, device);
        out.put("scanDevice", inserted == 1 ? device : jdbc.queryForObject(
            "SELECT scan_device FROM stock_take_scans WHERE session_id = ? AND piece_id = ? AND tenant_id = ?",
            String.class, sessionId, piece.id(), tenantId));

        out.put("pieceId", piece.id());
        out.put("alreadyScanned", inserted == 0);
        String classification = classify(sessionId, piece.id(), condition, piece.status());
        out.put("classification", classification);
        // 123ru7v3w65: why an out_of_scope piece isn't in this count (reason + context, absent when nothing fits).
        // Read-only; classification values are unchanged.
        if ("out_of_scope".equals(classification)) {
            out.putAll(StockTakeOutOfScope.reasonFor(jdbc, tenantId, sessionId, piece.id()));
        }
        // S5: after a place sticker, the piece is put on that place (the count above is unaffected).
        if (places) {
            Map<String, Object> placed = com.traceability.places.StockTakePlaces.placeScanned(
                jdbc, tenantId, sessionId, piece.id(), actorUserId, viaPhone, barcode);
            if (placed != null) out.put("placed", placed);
        }
        return out;
    }

    /**
     * Undo a scan (FR-21 Step 6.1 extension) — deletes the (session, piece) row so the
     * piece reverts to uncounted and a subsequent re-scan's idempotent INSERT (blocked
     * today by the very row this removes) succeeds again. Explicit delete, not an upsert
     * on /scan: a silent condition-flip on re-scan would be unsafe in a blind count — the
     * worker must deliberately undo before redoing.
     *
     * Idempotent: unscanning a piece that was never scanned (or already unscanned) is a
     * no-op, not an error — 0 rows affected either way. Same cross-tenant non-leak
     * posture as scan(): a piece invisible under this tenant's RLS is NOT_FOUND, never
     * distinguished from "genuinely doesn't exist".
     */
    @Transactional
    public void unscan(UUID sessionId, String pieceId) {
        UUID tenantId = TenantContext.require();
        requireOpenSession(sessionId, tenantId);

        Integer pieceCount = jdbc.queryForObject(
            "SELECT COUNT(*) FROM pieces WHERE id = ? AND tenant_id = ?",
            Integer.class, pieceId, tenantId);
        if (pieceCount == null || pieceCount == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Piece not found");
        }

        jdbc.update(
            "DELETE FROM stock_take_scans WHERE session_id = ? AND piece_id = ? AND tenant_id = ?",
            sessionId, pieceId, tenantId);
    }

    /**
     * - in snapshot, scanned condition agrees with status_at_open -> "match"
     * - in snapshot, disagrees -> "condition_mismatch"
     * - not in snapshot, piece's CURRENT live status is 'lost' -> "unexpected_resurfaced"
     *   (system thought it was gone; it just got scanned, so it's physically present)
     * - not in snapshot, received while the count was open (StockTakeDrift.receivedDuringCount)
     *   -> "match" / "condition_mismatch" against its LIVE status (123ru7v2cc0)
     * - not in snapshot, not lost (e.g. a different variant under a variant-subset scope)
     *   -> "out_of_scope" — a real outcome the spec's three named buckets don't enumerate but a
     *   blind scanner will still hit.
     */
    private String classify(UUID sessionId, String pieceId, String scannedCondition, String liveStatus) {
        UUID tenantId = TenantContext.require();
        String statusAtOpen = jdbc.query(
            "SELECT status_at_open FROM stock_take_expected WHERE session_id = ? AND piece_id = ? AND tenant_id = ?",
            rs -> rs.next() ? rs.getString("status_at_open") : null,
            sessionId, pieceId, tenantId);

        if (statusAtOpen != null) {
            String expectedCondition = "damaged".equals(statusAtOpen) ? "damaged" : "good";
            return expectedCondition.equals(scannedCondition) ? "match" : "condition_mismatch";
        }
        if ("lost".equals(liveStatus)) {
            return "unexpected_resurfaced";
        }
        // 123ru7v2cc0 (D1): a piece that arrived while the count was open is expected — judged against its LIVE status
        // (it has no status at open). StockTakeDrift is the one rule.
        if (Boolean.TRUE.equals(jdbc.queryForObject(StockTakeDrift.IS_RECEIVED_SQL, Boolean.class,
                sessionId, tenantId, pieceId))) {
            String expectedCondition = "damaged".equals(liveStatus) ? "damaged" : "good";
            return expectedCondition.equals(scannedCondition) ? "match" : "condition_mismatch";
        }
        return "out_of_scope";
    }

    // ── Flexible labeling slice 7: untagged counts ────────────────────────────

    /** Largest untagged count accepted for one variant: 5 digits, like the count field (a longer value is a scan). */
    static final int MAX_UNTAGGED_COUNT = 99_999;

    /**
     * Types (or, with {@code counted} null, clears) the untagged count for one variant of an open session.
     * Only for a switched-on tenant and a variant with untagged pieces in this session's snapshot. 0 is a real
     * count (every expected untagged piece is missing); a blank count blocks finalize.
     */
    @Transactional
    public Map<String, Object> setUntaggedCount(UUID sessionId, UUID variantId, Integer counted, UUID actorUserId) {
        UUID tenantId = TenantContext.require();
        requireOpenSession(sessionId, tenantId);
        if (!com.traceability.labels.FlexibleLabeling.enabled(jdbc, tenantId)) {
            throw com.traceability.labels.UntaggedException.untaggedCountUnavailable();
        }
        if (!StockTakeUntagged.inSnapshot(jdbc, tenantId, sessionId, variantId)) {
            throw com.traceability.labels.UntaggedException.notUntaggedInSession();
        }
        if (counted == null) {
            jdbc.update("DELETE FROM stock_take_untagged_counts WHERE session_id = ? AND variant_id = ? AND tenant_id = ?",
                sessionId, variantId, tenantId);
        } else {
            if (counted < 0 || counted > MAX_UNTAGGED_COUNT) {
                throw com.traceability.labels.UntaggedException.invalidUntaggedCount(MAX_UNTAGGED_COUNT);
            }
            jdbc.update(
                "INSERT INTO stock_take_untagged_counts (tenant_id, session_id, variant_id, counted, counted_by) " +
                "VALUES (?, ?, ?, ?, ?) " +
                "ON CONFLICT (session_id, variant_id) DO UPDATE SET counted = EXCLUDED.counted, " +
                "  counted_by = EXCLUDED.counted_by, counted_at = now()",
                tenantId, sessionId, variantId, counted, actorUserId);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sessionId", sessionId);
        out.put("variantId", variantId);
        out.put("counted", counted);
        return out;
    }

    /** The untagged rows for the counting screen — BLIND, no expected number (switch on only; empty otherwise). */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> untaggedCounts(UUID sessionId) {
        UUID tenantId = TenantContext.require();
        SessionRow session = requireSession(sessionId, tenantId);
        if (!com.traceability.labels.FlexibleLabeling.enabled(jdbc, tenantId)) return List.of();
        boolean open = "open".equals(session.status());
        return StockTakeUntagged.rows(jdbc, tenantId, sessionId, session.locationId(), open).stream()
            .map(StockTakeUntagged::toBlindResponse).toList();
    }

    // ── Step 6.1: list + detail reads ────────────────────────────────────────

    /**
     * Coverage/counted/expected are computed for every row (cheap two subqueries), but
     * are only meaningful while a session is 'open' — the frontend list screen only
     * displays them for open rows.
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> listSessions() {
        UUID tenantId = TenantContext.require();
        return jdbc.query(
            "SELECT s.id AS session_id, s.status, s.scope_type, s.opened_by, " +
            "       u.name AS opened_by_name, s.opened_at, " +
            "       (SELECT COUNT(*) FROM stock_take_expected se " +
            "        WHERE se.session_id = s.id AND se.status_at_open IN ('available','damaged') AND NOT se.untagged_at_open) AS expected, " +
            "       (SELECT COUNT(*) FROM stock_take_expected se " +
            "        JOIN stock_take_scans ts ON ts.session_id = se.session_id AND ts.piece_id = se.piece_id " +
            "        WHERE se.session_id = s.id AND se.status_at_open IN ('available','damaged') AND NOT se.untagged_at_open) AS counted " +
            "FROM stock_take_sessions s " +
            "LEFT JOIN users u ON u.id = s.opened_by " +
            "WHERE s.tenant_id = ? " +
            "ORDER BY s.opened_at DESC",
            (rs, rowNum) -> {
                long expected = rs.getLong("expected");
                long counted = rs.getLong("counted");
                double coveragePercent = expected == 0 ? 100.0 : Math.round(10000.0 * counted / expected) / 100.0;

                Map<String, Object> m = new LinkedHashMap<>();
                m.put("sessionId", rs.getObject("session_id", UUID.class));
                m.put("status", rs.getString("status"));
                m.put("scopeType", rs.getString("scope_type"));
                m.put("openedBy", rs.getObject("opened_by", UUID.class));
                m.put("openedByName", rs.getString("opened_by_name"));
                m.put("openedAt", rs.getObject("opened_at", java.time.OffsetDateTime.class));
                m.put("coveragePercent", coveragePercent);
                m.put("counted", counted);
                m.put("expected", expected);
                return m;
            },
            tenantId);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> getSessionDetail(UUID sessionId) {
        UUID tenantId = TenantContext.require();

        Map<String, Object> row = jdbc.query(
            "SELECT s.id AS session_id, s.status, s.scope_type, s.location_id, s.complete_count, " +
            "       s.opened_by, u1.name AS opened_by_name, s.opened_at, " +
            "       s.finalized_by, u2.name AS finalized_by_name, s.finalized_at, s.note " +
            "FROM stock_take_sessions s " +
            "LEFT JOIN users u1 ON u1.id = s.opened_by " +
            "LEFT JOIN users u2 ON u2.id = s.finalized_by " +
            "WHERE s.id = ? AND s.tenant_id = ?",
            rs -> {
                if (!rs.next()) return null;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("sessionId", rs.getObject("session_id", UUID.class));
                m.put("status", rs.getString("status"));
                m.put("scopeType", rs.getString("scope_type"));
                m.put("locationId", rs.getObject("location_id", UUID.class));
                m.put("completeCount", rs.getBoolean("complete_count"));
                m.put("openedBy", rs.getObject("opened_by", UUID.class));
                m.put("openedByName", rs.getString("opened_by_name"));
                m.put("openedAt", rs.getObject("opened_at", java.time.OffsetDateTime.class));
                m.put("finalizedBy", rs.getObject("finalized_by", UUID.class));
                m.put("finalizedByName", rs.getString("finalized_by_name"));
                m.put("finalizedAt", rs.getObject("finalized_at", java.time.OffsetDateTime.class));
                m.put("note", rs.getString("note"));
                return m;
            },
            sessionId, tenantId);

        if (row == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Stock take session not found");
        }
        Map<String, Object> sync = loadShopifySync(sessionId, tenantId);
        row.put("shopifySync", sync);
        // 123ru7v3w65: open transfers into / out of the location with in-scope pieces (open sessions, non-empty only).
        if ("open".equals(row.get("status"))) {
            List<UUID> scope = "variant_subset".equals(row.get("scopeType"))
                ? jdbc.queryForList("SELECT variant_id FROM stock_take_scope_variants WHERE session_id = ? AND tenant_id = ?",
                    UUID.class, sessionId, tenantId)
                : null;
            List<Map<String, Object>> openTransfers =
                StockTakeOutOfScope.openTransfers(jdbc, tenantId, (UUID) row.get("locationId"), scope);
            if (!openTransfers.isEmpty()) row.put("openTransfers", openTransfers);
        }
        // S5: the place being counted (present only once a place sticker was scanned).
        if (com.traceability.places.Places.enabled(jdbc, tenantId)) {
            var counting = com.traceability.places.StockTakePlaces.countingPlace(jdbc, tenantId, sessionId);
            if (counting != null) row.put("countingPlace", counting);
        }
        // Close summary (2026-10-01): every write-off in Traced (any origin), and separately what
        // actually reached Shopify — damaged / on-hold write-offs never do.
        row.put("writtenOff", jdbc.queryForObject(
            "SELECT COUNT(*) FROM piece_events WHERE tenant_id = ? AND to_status = 'lost'::piece_status " +
            "  AND metadata->>'reason' = 'stock_take_missing' AND metadata->>'session_id' = ?",
            Integer.class, tenantId, sessionId.toString()));
        List<Integer> pushed = jdbc.queryForList(
            "SELECT COALESCE((SELECT SUM(value::int) FROM jsonb_each_text(payload->'deltas')), 0)::int " +
            "FROM stock_take_shopify_syncs WHERE session_id = ? AND tenant_id = ? AND status = 'pushed'",
            Integer.class, sessionId, tenantId);
        row.put("pushedToShopify", pushed.isEmpty() ? 0 : pushed.get(0));
        // Flexible labeling slice 7: the counting screen's untagged rows — BLIND, no expected number (switch on
        // only — absent otherwise). Expected vs counted is on the reconciliation (Review) only.
        if (com.traceability.labels.FlexibleLabeling.enabled(jdbc, tenantId)) {
            boolean open = "open".equals(row.get("status"));
            row.put("untagged", StockTakeUntagged.rows(jdbc, tenantId, sessionId, (UUID) row.get("locationId"), open).stream()
                .map(StockTakeUntagged::toBlindResponse).toList());
        }
        return row;
    }

    /** null until finalize; deltas enriched with variant title/sku for the sync panel. */
    private Map<String, Object> loadShopifySync(UUID sessionId, UUID tenantId) {
        record SyncRow(String status, String payload, java.time.OffsetDateTime pushedAt, String error) {}
        SyncRow sync = jdbc.query(
            "SELECT status, payload::text AS payload, pushed_at, error " +
            "FROM stock_take_shopify_syncs WHERE session_id = ? AND tenant_id = ?",
            rs -> rs.next() ? new SyncRow(
                rs.getString("status"), rs.getString("payload"),
                rs.getObject("pushed_at", java.time.OffsetDateTime.class), rs.getString("error")) : null,
            sessionId, tenantId);
        if (sync == null) return null;

        List<Map<String, Object>> deltas = new ArrayList<>();
        try {
            JsonNode payload = mapper.readTree(sync.payload());
            Iterator<Map.Entry<String, JsonNode>> fields = payload.path("deltas").fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                UUID variantId = UUID.fromString(field.getKey());
                int qty = field.getValue().asInt();
                Map<String, Object> variantRow = jdbc.query(
                    "SELECT title, sku FROM variants WHERE id = ? AND tenant_id = ?",
                    rs -> rs.next() ? Map.of(
                        "variantTitle", rs.getString("title") == null ? "" : rs.getString("title"),
                        "sku", rs.getString("sku") == null ? "" : rs.getString("sku")) : Map.of(),
                    variantId, tenantId);
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("variantId", variantId);
                d.put("variantTitle", variantRow.get("variantTitle"));
                d.put("sku", variantRow.get("sku"));
                d.put("delta", qty);
                deltas.add(d);
            }
        } catch (Exception ignored) {
            // Malformed/empty payload — surface an empty delta list rather than fail the GET.
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", sync.status());
        out.put("deltas", deltas);
        out.put("referenceDocumentUri", "traced://stock-take/" + sessionId);
        out.put("pushedAt", sync.pushedAt());
        out.put("error", sync.error());
        return out;
    }

    // ── Summary — landing analytics band (derive-on-read, 4 cheap indexed aggregates) ──

    /**
     * avgVariancePercent is null (not 0.0) when no finalized session exists yet — "no
     * history" and "counts were perfect" must never share a number. Ratio-of-sums
     * (weighted) over ALL finalized sessions, not a mean of per-session percentages: one
     * big session isn't diluted by many small ones, and it costs one indexed query instead
     * of N. piecesWrittenOff reuses finalizeSession()'s own predicate verbatim (adjusted →
     * lost, reason=stock_take_missing) — the same rows that produced every historical
     * Shopify decrement, not a parallel/approximate count.
     */
    public record StockTakeSummaryCounts(
        long countsThisMonth, long piecesWrittenOff, Double avgVariancePercent, long openSessions) {}

    @Transactional(readOnly = true)
    public StockTakeSummaryCounts summary() {
        UUID tenantId = TenantContext.require();

        Long countsThisMonth = jdbc.queryForObject(
            "SELECT COUNT(*) FROM stock_take_sessions " +
            "WHERE tenant_id = ? AND opened_at >= date_trunc('month', now())",
            Long.class, tenantId);

        Long piecesWrittenOff = jdbc.queryForObject(
            "SELECT COUNT(*) FROM piece_events " +
            "WHERE tenant_id = ? AND event_type = 'adjusted' AND to_status = 'lost'::piece_status " +
            "  AND metadata->>'reason' = 'stock_take_missing'",
            Long.class, tenantId);

        Long openSessions = jdbc.queryForObject(
            "SELECT COUNT(*) FROM stock_take_sessions WHERE tenant_id = ? AND status = 'open'",
            Long.class, tenantId);

        record VarianceInputs(long expectedOnShelf, long counted) {}
        VarianceInputs variance = jdbc.query(
            "SELECT " +
            "  COUNT(*) FILTER (WHERE se.status_at_open IN ('available','damaged')) AS expected_on_shelf, " +
            "  COUNT(*) FILTER (WHERE se.status_at_open IN ('available','damaged') AND ts.id IS NOT NULL) AS counted " +
            "FROM stock_take_expected se " +
            "JOIN stock_take_sessions sts ON sts.id = se.session_id " +
            "LEFT JOIN stock_take_scans ts ON ts.session_id = se.session_id AND ts.piece_id = se.piece_id " +
            "WHERE sts.tenant_id = ? AND sts.status = 'finalized' AND NOT se.untagged_at_open",
            rs -> {
                rs.next();
                return new VarianceInputs(rs.getLong("expected_on_shelf"), rs.getLong("counted"));
            },
            tenantId);

        Double avgVariancePercent = variance.expectedOnShelf() == 0
            ? null
            : Math.round(((variance.expectedOnShelf() - variance.counted()) * 10000.0) / variance.expectedOnShelf()) / 100.0;

        return new StockTakeSummaryCounts(countsThisMonth, piecesWrittenOff, avgVariancePercent, openSessions);
    }

    // ── Shared session lookup (used by scan/reconciliation in later steps) ──

    record SessionRow(UUID id, String status, String scopeType, UUID locationId,
                       boolean completeCount) {}

    SessionRow requireOpenSession(UUID sessionId, UUID tenantId) {
        SessionRow row = requireSession(sessionId, tenantId);
        if (!"open".equals(row.status())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Stock take session is not open (status=" + row.status() + ")");
        }
        return row;
    }

    /** No status check — reconciliation must be viewable for finalized/cancelled sessions too. */
    SessionRow requireSession(UUID sessionId, UUID tenantId) {
        SessionRow row = jdbc.query(
            "SELECT id, status, scope_type, location_id, complete_count " +
            "FROM stock_take_sessions WHERE id = ? AND tenant_id = ?",
            rs -> rs.next() ? new SessionRow(
                rs.getObject("id", UUID.class),
                rs.getString("status"),
                rs.getString("scope_type"),
                rs.getObject("location_id", UUID.class),
                rs.getBoolean("complete_count")) : null,
            sessionId, tenantId);
        if (row == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Stock take session not found");
        }
        return row;
    }
}
