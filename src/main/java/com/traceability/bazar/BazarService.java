package com.traceability.bazar;

import com.traceability.inventory.TransferService;
import com.traceability.tenancy.TenantContext;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.Date;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Bazar POS B1 — a bazar event, its ONE linked send-out-and-back transfer and its per-event prices.
 *
 * <ul>
 *   <li>The event's stock goes out on a round_trip transfer of type 'bazar', main warehouse → a location of type
 *       'event' (Traced-only, never a Shopify location). Scan-out and Mark sent are TransferService's own paths
 *       ({@code scanOutForBazar} / {@code markSentForBazar} — no copy of the logic); Mark sent claims the existing
 *       {@code pushTransferOut} −N at the Traced Main Warehouse. Every generic Transfers action refuses the transfer
 *       (BAZAR_TRANSFER_LOCKED).</li>
 *   <li>B8 — online stock per bazar ({@link BazarOnlineStock}): 'remove' (default) or 'leave', written on the event
 *       location under FOR UPDATE at create / reuse and by {@link #setOnlineStock} while the event is a draft and its
 *       transfer is preparing; Mark sent holds the location under a share lock so the transfer's snapshot is the mode
 *       the owner saw. 'leave' = TransferShopifySync writes no claim row (the snapshot is the record).</li>
 *   <li>Prices ({@link BazarPricing}) are Traced-only — no Shopify write of any kind here.</li>
 *   <li>Start: draft → live, only once the transfer is sent; at most one live event per location.</li>
 * </ul>
 * Every method needs {@code tenants.bazar_enabled} (404 BAZAR_NOT_ENABLED when off).
 */
@Service
public class BazarService {

    static final Set<String> PAYMENT_METHODS = Set.of("cash", "card", "instapay");
    static final Set<String> SELLER_ROLES    = Set.of("owner", "manager", "worker");

    private final JdbcTemplate    jdbc;
    private final TransferService transfers;

    private final BazarCatalogService catalogs;

    /** U1d: whether Main reconcile writes for the tenant's store — Keep showing online needs it. */
    private com.traceability.inventory.MainReconcileService reconcile;

    /** Kashier S6b — Bazar POS in the plan + the location limit. Optional: a hand-built service (tests) has none. */
    private com.traceability.billing.entitlements.EntitlementGuard entitlementGuard;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setEntitlementGuard(com.traceability.billing.entitlements.EntitlementGuard entitlementGuard) {
        this.entitlementGuard = entitlementGuard;
    }

    public BazarService(JdbcTemplate jdbc, TransferService transfers, BazarCatalogService catalogs) {
        this.jdbc      = jdbc;
        this.transfers = transfers;
        this.catalogs  = catalogs;
    }

    @org.springframework.beans.factory.annotation.Autowired
    void setMainReconcile(com.traceability.inventory.MainReconcileService reconcile) { this.reconcile = reconcile; }

    /**
     * U1d — Keep showing online ('leave') is available only while Main reconcile WRITES for this tenant's store
     * (MainReconcileService.writesFor — the reconcile configuration itself): a Keep bazar's sales come off Shopify only
     * through those writes. False → setting 'leave' and Mark sent on a 'leave' location answer 409
     * BAZAR_KEEP_UNAVAILABLE; a transfer already sent is never touched.
     */
    public boolean keepAvailable(UUID tenantId) {
        return reconcile != null && reconcile.writesFor(tenantId);
    }

    /** U1d — GET /bazar-events/online-stock: what the New bazar form may offer, before any bazar exists. */
    @Transactional(readOnly = true)
    public Map<String, Object> onlineStockOptions() {
        UUID tenantId = requireEnabled();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("keep_available", keepAvailable(tenantId));
        return out;
    }

    private void requireKeepAvailable(UUID tenantId, String mode) {
        if (BazarOnlineStock.LEAVE.equals(mode) && !keepAvailable(tenantId)) throw BazarOnlineStock.keepUnavailable();
    }

    // ── Create ───────────────────────────────────────────────────────────────

    /** Exactly one of {@code locationId} (reuse an 'event' location) / {@code locationName} (create one). */
    public record CreateEvent(String name, LocalDate startsOn, LocalDate endsOn,
                              UUID locationId, String locationName,
                              List<String> paymentMethods, List<String> sellerRoles,
                              String shopifySyncMode, BigDecimal discountPct, BigDecimal roundTo) {}

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Map<String, Object> create(CreateEvent req, UUID actorUserId) {
        UUID tenantId = requireEnabled();
        // Kashier S6b — a NEW bazar needs Bazar POS in the plan (Pro / Max): 403 PLAN_FEATURE_LOCKED otherwise (2026-12-10).
        if (entitlementGuard != null) {
            entitlementGuard.requireFeature(tenantId,
                com.traceability.billing.entitlements.Entitlements.FEATURE_BAZAR_POS, "bazar_event_create");
        }

        String mode = req.shopifySyncMode() == null ? BazarOnlineStock.REMOVE : req.shopifySyncMode();
        if (!BazarOnlineStock.MODES.contains(mode)) throw BazarOnlineStock.invalidMode();
        requireKeepAvailable(tenantId, mode);
        String name = req.name() == null ? "" : req.name().trim();
        if (name.isEmpty() || name.length() > 80) {
            throw invalid("Give the bazar a name (up to 80 characters).", "اكتب اسمًا للبازار (حتى 80 حرفًا).");
        }
        if (req.startsOn() == null || req.endsOn() == null) {
            throw invalid("Choose the bazar's start and end dates.", "اختر تاريخ بداية ونهاية البازار.");
        }
        if (req.endsOn().isBefore(req.startsOn())) {
            throw invalid("The end date can't be before the start date.", "لا يمكن أن يكون تاريخ النهاية قبل تاريخ البداية.");
        }
        String[] methods = subset(req.paymentMethods(), List.of("cash"), PAYMENT_METHODS,
            "Payment methods must be cash, card or instapay.", "طرق الدفع يجب أن تكون نقدًا أو بطاقة أو إنستاباي.");
        String[] roles = subset(req.sellerRoles(), List.of("owner", "manager"), SELLER_ROLES,
            "Seller roles must be owner, manager or worker.", "أدوار البائعين يجب أن تكون مالك أو مدير أو عامل.");
        validateRule(req.discountPct(), req.roundTo());

        UUID locationId = resolveLocation(tenantId, req.locationId(), req.locationName(), mode);
        UUID transferId = transfers.createBazarTransfer(locationId, actorUserId);

        UUID id = UUID.randomUUID();
        jdbc.update(
            "INSERT INTO bazar_events (id, tenant_id, name, starts_on, ends_on, location_id, transfer_id, " +
            "  payment_methods, seller_roles, discount_pct, round_to, created_by) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?::text[], ?::text[], ?, ?, ?)",
            id, tenantId, name, Date.valueOf(req.startsOn()), Date.valueOf(req.endsOn()), locationId, transferId,
            pgArray(methods), pgArray(roles), req.discountPct(), req.roundTo(), actorUserId);
        return detail(tenantId, id);
    }

    private UUID resolveLocation(UUID tenantId, UUID locationId, String locationName, String mode) {
        boolean hasName = locationName != null && !locationName.isBlank();
        if ((locationId == null) == !hasName) {
            throw invalid("Choose an existing bazar location or name a new one.",
                "اختر موقع بازار موجودًا أو اكتب اسم موقع جديد.");
        }
        if (locationId != null) {
            // FOR UPDATE: the chosen mode is written onto the location; the Settings switch waits for this create.
            List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT type::text AS type, is_fulfillment, shopify_location_id, shopify_sync_mode " +
                "FROM locations WHERE id = ? AND tenant_id = ? AND archived_at IS NULL FOR UPDATE", locationId, tenantId);
            if (rows.isEmpty()) {   // Kashier S6b: an archived location (V265) can't host a bazar
                throw new BazarException(BazarException.Code.BAZAR_LOCATION_NOT_FOUND,
                    "Location not found.", "لم يتم العثور على الموقع.", HttpStatus.UNPROCESSABLE_ENTITY);
            }
            Map<String, Object> l = rows.get(0);
            if (!"event".equals(l.get("type")) || Boolean.TRUE.equals(l.get("is_fulfillment"))
                    || l.get("shopify_location_id") != null) {
                throw new BazarException(BazarException.Code.BAZAR_LOCATION_NOT_EVENT,
                    "Pick a bazar (event) location, not a warehouse or shop.",
                    "اختر موقع بازار (فعالية)، وليس مستودعًا أو متجرًا.", HttpStatus.UNPROCESSABLE_ENTITY);
            }
            if (!mode.equals(l.get("shopify_sync_mode"))) {
                if (BazarOnlineStock.unsentBazarsAt(jdbc, tenantId, locationId, null) > 0) {
                    throw BazarOnlineStock.conflict(jdbc, tenantId, locationId, null);
                }
                jdbc.update("UPDATE locations SET shopify_sync_mode = ? WHERE id = ? AND tenant_id = ?", mode, locationId, tenantId);
            }
            return locationId;
        }
        String name = locationName.trim();
        if (name.length() < 3) {
            throw invalid("Location name must be at least 3 characters.", "يجب أن يتكون اسم الموقع من 3 أحرف على الأقل.");
        }
        // Kashier S6b — a new bazar location counts against the plan's location limit (409 LOCATION_LIMIT_REACHED).
        if (entitlementGuard != null) {
            entitlementGuard.checkLocations(tenantId,
                com.traceability.billing.entitlements.EntitlementGuard.BAZAR_LOCATION_CREATE);
        }
        Integer taken = jdbc.queryForObject(
            "SELECT COUNT(*) FROM locations WHERE tenant_id = ? AND lower(trim(name)) = lower(?)",
            Integer.class, tenantId, name);
        if (taken != null && taken > 0) {
            throw new BazarException(BazarException.Code.BAZAR_LOCATION_NAME_TAKEN,
                "A location with this name already exists — pick it instead, or use another name.",
                "يوجد موقع بهذا الاسم بالفعل — اختره أو استخدم اسمًا آخر.", HttpStatus.CONFLICT);
        }
        // Traced-only: never a Shopify location (only the fulfillment location ever syncs — LocationController).
        UUID id = UUID.randomUUID();
        jdbc.update(
            "INSERT INTO locations (id, tenant_id, name, type, is_default, is_fulfillment, shopify_sync_mode) " +
            "VALUES (?, ?, ?, 'event'::location_type, false, false, ?)", id, tenantId, name, mode);
        return id;
    }

    // ── Send out (TransferService's own paths) ───────────────────────────────

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TransferService.ScanOutResult scanOut(UUID eventId, String barcode, UUID actorUserId, boolean viaPhone) {
        UUID tenantId = requireEnabled();
        Map<String, Object> ev = event(tenantId, eventId, false);
        if ("ended".equals(ev.get("status"))) throw ended();
        UUID transferId = (UUID) ev.get("transfer_id");
        TransferService.ScanOutResult r = transfers.scanOutForBazar(transferId, barcode, actorUserId, viaPhone);
        if (r.success()) {
            ensurePrice(tenantId, ev, r.variantId());
        }
        return r;
    }

    /**
     * B7d / U1c — send {@code quantity} pieces of a size without scanning them: stock WITHOUT a label only (a
     * labelled piece is scanned). Traced picks them at the main warehouse, oldest first; fewer unlabelled than asked →
     * those are sent and the answer is SENT_PARTIAL with its message; none → 409 BAZAR_PIECES_HAVE_LABELS (labelled
     * ones there) or BAZAR_NOT_ENOUGH_AT_MAIN (TransferService.scanOutByCountForBazar). The same
     * {@code clientRequestId} again returns the first answer and sends nothing more.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TransferService.CountResult sendByCount(UUID eventId, UUID variantId, Integer quantity,
                                                   String clientRequestId, UUID actorUserId) {
        UUID tenantId = requireEnabled();
        String crid = requestId(clientRequestId);
        Map<String, Object> ev = event(tenantId, eventId, false);
        if ("ended".equals(ev.get("status"))) throw ended();
        if (variantId == null) throw invalid("Choose a product and size.", "اختر منتجًا ومقاسًا.");
        requireVariant(tenantId, variantId);
        TransferService.CountResult r = transfers.scanOutByCountForBazar((UUID) ev.get("transfer_id"), variantId,
            quantity == null ? 0 : quantity, actorUserId, crid);
        if (!r.success()) throw countRefused(r);
        ensurePrice(tenantId, ev, r.variantId());
        return r;
    }

    /**
     * B9c — the guided setup puts its batch on the bazar's send: exactly the pieces of the batch's receipts still at
     * Main (TransferService.scanOutReceiptPiecesForBazar — the same claim-and-send as a scan). Draft events only; each
     * size sent gets its price row like a first scan-out. ONE caller: BazarSetupService (behind its gate).
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TransferService.ReceiptSendResult sendReceipts(UUID eventId, List<UUID> receiptIds, String clientRequestId,
                                                          UUID actorUserId) {
        UUID tenantId = requireEnabled();
        String crid = requestId(clientRequestId);
        Map<String, Object> ev = event(tenantId, eventId, false);
        if ("ended".equals(ev.get("status"))) throw ended();
        if (!"draft".equals(ev.get("status"))) throw notDraft();
        TransferService.ReceiptSendResult r = transfers.scanOutReceiptPiecesForBazar((UUID) ev.get("transfer_id"),
            receiptIds, actorUserId, crid);
        if (!r.success()) {
            if ("TRANSFER_NOT_OPEN".equals(r.code())) {
                throw new BazarException(BazarException.Code.BAZAR_SEND_CLOSED, r.messageEn(), r.messageAr(),
                    HttpStatus.CONFLICT);
            }
            throw new BazarException(BazarException.Code.BAZAR_EVENT_NOT_FOUND,
                "Bazar not found.", "لم يتم العثور على البازار.", HttpStatus.NOT_FOUND);
        }
        for (UUID v : r.variantIds()) ensurePrice(tenantId, ev, v);
        return r;
    }

    /**
     * B7d — take pieces back off the send before Mark sent: one scanned piece by its code (exactly one of
     * {@code code}), or {@code quantity} pieces of a size, the newest added first. Each piece is back available at
     * the main warehouse, nothing reaches Shopify. The same {@code clientRequestId} again changes nothing more.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TransferService.CountResult removeFromSend(UUID eventId, String code, UUID variantId, Integer quantity,
                                                      String clientRequestId, UUID actorUserId) {
        UUID tenantId = requireEnabled();
        String crid = requestId(clientRequestId);
        Map<String, Object> ev = event(tenantId, eventId, false);
        if ("ended".equals(ev.get("status"))) throw ended();
        boolean byCode = code != null && !code.isBlank();
        if (byCode == (variantId != null)) {
            throw invalid("Remove one scanned piece, or a number of one size.", "احذف قطعة ممسوحة واحدة، أو عددًا من مقاس واحد.");
        }
        UUID transferId = (UUID) ev.get("transfer_id");
        TransferService.CountResult r = byCode
            ? transfers.removeScannedFromSendForBazar(transferId, code, actorUserId, crid)
            : transfers.removeCountFromSendForBazar(transferId, variantId, quantity == null ? 0 : quantity, actorUserId, crid);
        if (!r.success()) throw countRefused(r);
        return withLabelledCodes(tenantId, r);
    }

    /** U1b: the removed pieces' label codes (pieces with a short code), by code — names what to put back on the shelf. */
    private TransferService.CountResult withLabelledCodes(UUID tenantId, TransferService.CountResult r) {
        if (r.pieceIds() == null || r.pieceIds().isEmpty()) return r.withLabelledCodes(List.of());
        String in = String.join(", ", java.util.Collections.nCopies(r.pieceIds().size(), "?"));
        List<Object> args = new java.util.ArrayList<>(List.of(tenantId));
        args.addAll(r.pieceIds());
        return r.withLabelledCodes(jdbc.queryForList(
            "SELECT short_code FROM pieces WHERE tenant_id = ? AND short_code IS NOT NULL AND id IN (" + in + ") " +
            "ORDER BY short_code", String.class, args.toArray()));
    }

    private static String requestId(String clientRequestId) {
        String crid = clientRequestId == null ? "" : clientRequestId.trim();
        if (crid.isEmpty() || crid.length() > 100) {
            throw invalid("Missing request id (client_request_id).", "معرّف الطلب مفقود (client_request_id).");
        }
        return crid;
    }

    private static BazarException countRefused(TransferService.CountResult r) {
        return switch (r.code()) {
            case "NOT_ENOUGH_AT_MAIN" -> new BazarException(BazarException.Code.BAZAR_NOT_ENOUGH_AT_MAIN,
                r.messageEn(), r.messageAr(), HttpStatus.CONFLICT, Map.of("available", r.available()));
            case "PIECES_HAVE_LABELS" -> new BazarException(BazarException.Code.BAZAR_PIECES_HAVE_LABELS,
                r.messageEn(), r.messageAr(), HttpStatus.CONFLICT,
                Map.of("labelled_at_main", r.labelledAtMain() == null ? 0 : r.labelledAtMain()));
            case "NOT_ON_THIS_SEND" -> new BazarException(BazarException.Code.BAZAR_NOT_ON_SEND,
                r.messageEn(), r.messageAr(), HttpStatus.CONFLICT, Map.of("on_send", r.available()));
            case "TRANSFER_NOT_OPEN" -> new BazarException(BazarException.Code.BAZAR_SEND_CLOSED,
                r.messageEn(), r.messageAr(), HttpStatus.CONFLICT);
            case "INVALID_QUANTITY" -> invalid(r.messageEn(), r.messageAr());
            default -> new BazarException(BazarException.Code.BAZAR_EVENT_NOT_FOUND,
                "Bazar not found.", "لم يتم العثور على البازار.", HttpStatus.NOT_FOUND);
        };
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Map<String, Object> markSent(UUID eventId, UUID actorUserId) {
        UUID tenantId = requireEnabled();
        Map<String, Object> ev = event(tenantId, eventId, true);
        if (!"draft".equals(ev.get("status"))) throw notDraft();
        // B8: hold the location's mode under a share lock until the send (and its snapshot, claimSend) commits —
        // the Settings switch can't change it under this send. 'leave' → claimSend writes no row (Shopify untouched).
        List<String> locMode = jdbc.queryForList(
            "SELECT shopify_sync_mode FROM locations WHERE id = ? AND tenant_id = ? FOR SHARE",
            String.class, ev.get("location_id"), tenantId);
        // U1d: a Keep send only while Main reconcile writes for the store — else switch to Remove, then send.
        if (!locMode.isEmpty()) requireKeepAvailable(tenantId, locMode.get(0));
        transfers.markSentForBazar((UUID) ev.get("transfer_id"), actorUserId);
        return detail(tenantId, eventId);
    }

    // ── Online stock (B8) ────────────────────────────────────────────────────

    /**
     * Changes the bazar's online stock choice — only while the event is a draft and its transfer is still being
     * prepared (409 BAZAR_ONLINE_STOCK_LOCKED after Mark sent: the snapshot is final). Written onto the event location
     * under FOR UPDATE; 409 BAZAR_ONLINE_STOCK_CONFLICT while another unsent bazar shares the location.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Map<String, Object> setOnlineStock(UUID eventId, String mode, UUID actorUserId) {
        UUID tenantId = requireEnabled();
        if (mode == null || !BazarOnlineStock.MODES.contains(mode)) throw BazarOnlineStock.invalidMode();
        Map<String, Object> ev = event(tenantId, eventId, true);
        if ("ended".equals(ev.get("status"))) throw ended();
        if (!"draft".equals(ev.get("status"))) throw BazarOnlineStock.locked();
        requireKeepAvailable(tenantId, mode);
        String transferStatus = jdbc.queryForObject(
            "SELECT status FROM transfers WHERE id = ? AND tenant_id = ? FOR SHARE",
            String.class, ev.get("transfer_id"), tenantId);
        if (!"preparing".equals(transferStatus)) throw BazarOnlineStock.locked();
        UUID locationId = (UUID) ev.get("location_id");
        String current = jdbc.queryForObject(
            "SELECT shopify_sync_mode FROM locations WHERE id = ? AND tenant_id = ? FOR UPDATE",
            String.class, locationId, tenantId);
        if (!mode.equals(current)) {
            if (BazarOnlineStock.unsentBazarsAt(jdbc, tenantId, locationId, eventId) > 0) {
                throw BazarOnlineStock.conflict(jdbc, tenantId, locationId, eventId);
            }
            jdbc.update("UPDATE locations SET shopify_sync_mode = ? WHERE id = ? AND tenant_id = ?", mode, locationId, tenantId);
        }
        return detail(tenantId, eventId);
    }

    // ── Delete (U1b) ─────────────────────────────────────────────────────────

    /**
     * U1b — deletes a DRAFT bazar while nothing was ever scanned out for it: soft delete (deleted_at / deleted_by,
     * V243 — app_user has no DELETE on bazar_events) and its linked transfer cancelled through
     * {@link TransferService#cancelForBazar} (the generic cancel's "never scanned" rule, plus pieces taken back off
     * the send). Refused (409 BAZAR_EVENT_NOT_DRAFT) once the event started or its stock was sent; 422
     * TRANSFER_HAS_PIECES once anything was scanned out. Every bazar read leaves the event out afterwards.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void delete(UUID eventId, UUID actorUserId) {
        UUID tenantId = requireEnabled();
        Map<String, Object> ev = event(tenantId, eventId, true);
        if (!"draft".equals(ev.get("status"))) throw notDraft();
        String transferStatus = jdbc.queryForObject("SELECT status FROM transfers WHERE id = ? AND tenant_id = ?",
            String.class, ev.get("transfer_id"), tenantId);
        if (!"preparing".equals(transferStatus)) {
            throw new BazarException(BazarException.Code.BAZAR_CANT_DELETE,
                "The stock was already sent to this bazar, so it can't be deleted.",
                "تم إرسال البضاعة إلى هذا البازار بالفعل، لذلك لا يمكن حذفه.", HttpStatus.CONFLICT);
        }
        transfers.cancelForBazar((UUID) ev.get("transfer_id"), actorUserId);
        jdbc.update("UPDATE bazar_events SET deleted_at = now(), deleted_by = ?, updated_at = now() " +
            "WHERE id = ? AND tenant_id = ? AND status = 'draft' AND deleted_at IS NULL", actorUserId, eventId, tenantId);
    }

    // ── Start ────────────────────────────────────────────────────────────────

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Map<String, Object> start(UUID eventId, UUID actorUserId) {
        UUID tenantId = requireEnabled();
        // Kashier S6b — starting a planned bazar is a new event's days: Bazar POS in the plan. A live one runs on.
        if (entitlementGuard != null) {
            entitlementGuard.requireFeature(tenantId,
                com.traceability.billing.entitlements.Entitlements.FEATURE_BAZAR_POS, "bazar_event_start");
        }
        Map<String, Object> ev = event(tenantId, eventId, true);
        if (!"draft".equals(ev.get("status"))) throw notDraft();
        String transferStatus = jdbc.queryForObject(
            "SELECT status FROM transfers WHERE id = ? AND tenant_id = ? FOR SHARE",
            String.class, ev.get("transfer_id"), tenantId);
        if (!"sent".equals(transferStatus)) {
            throw new BazarException(BazarException.Code.BAZAR_TRANSFER_NOT_SENT,
                "Send the stock to the bazar (Mark as sent) before starting it.",
                "أرسل البضاعة إلى البازار (تأكيد الإرسال) قبل بدء البازار.", HttpStatus.CONFLICT);
        }
        // The location row lock serialises two starts at one location; the partial UNIQUE index is the backstop.
        jdbc.queryForList("SELECT id FROM locations WHERE id = ? AND tenant_id = ? FOR UPDATE",
            ev.get("location_id"), tenantId);
        Integer live = jdbc.queryForObject(
            "SELECT COUNT(*) FROM bazar_events WHERE tenant_id = ? AND location_id = ? AND status = 'live'",
            Integer.class, tenantId, ev.get("location_id"));
        if (live != null && live > 0) {
            throw new BazarException(BazarException.Code.BAZAR_LOCATION_HAS_LIVE_EVENT,
                "Another bazar is already live at this location. End it first.",
                "يوجد بازار آخر جارٍ في هذا الموقع. أنهِه أولًا.", HttpStatus.CONFLICT);
        }
        jdbc.update(
            "UPDATE bazar_events SET status = 'live', started_at = now(), started_by = ?, updated_at = now() " +
            "WHERE id = ? AND tenant_id = ? AND status = 'draft'", actorUserId, eventId, tenantId);
        // B7a: the price sheet's product numbers, first by product title then colour (stable for the event).
        catalogs.assignAtStart(tenantId, eventId);
        return detail(tenantId, eventId);
    }

    // ── Prices ───────────────────────────────────────────────────────────────

    /** Sets the event's bulk rule (both null = no rule) and recomputes every non-override price. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public List<Map<String, Object>> setBulkRule(UUID eventId, BigDecimal discountPct, BigDecimal roundTo,
                                                 UUID actorUserId) {
        UUID tenantId = requireEnabled();
        Map<String, Object> ev = event(tenantId, eventId, true);
        if ("ended".equals(ev.get("status"))) throw ended();
        validateRule(discountPct, roundTo);
        jdbc.update("UPDATE bazar_events SET discount_pct = ?, round_to = ?, updated_at = now() " +
            "WHERE id = ? AND tenant_id = ?", discountPct, roundTo, eventId, tenantId);
        ev.put("discount_pct", discountPct);
        ev.put("round_to", roundTo);
        List<Map<String, Object>> variants = jdbc.queryForList(
            "SELECT v.id, v.price FROM variants v WHERE v.tenant_id = ? AND v.id IN (" + eventVariantsSql() + ")",
            tenantId, eventId, tenantId, eventId, tenantId);
        for (Map<String, Object> v : variants) {
            BazarPricing.Priced p = BazarPricing.forVariant((BigDecimal) v.get("price"), discountPct, roundTo);
            if (p == null) continue;
            jdbc.update(
                "INSERT INTO bazar_event_prices (tenant_id, event_id, variant_id, price, source, updated_by) " +
                "VALUES (?, ?, ?, ?, ?, ?) " +
                "ON CONFLICT (event_id, variant_id) DO UPDATE SET price = EXCLUDED.price, source = EXCLUDED.source, " +
                "  updated_at = now(), updated_by = EXCLUDED.updated_by " +
                "WHERE bazar_event_prices.source <> 'override'",
                tenantId, eventId, v.get("id"), p.price(), p.source(), actorUserId);
        }
        return prices(tenantId, eventId);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public List<Map<String, Object>> setOverride(UUID eventId, UUID variantId, BigDecimal price, UUID actorUserId) {
        UUID tenantId = requireEnabled();
        Map<String, Object> ev = event(tenantId, eventId, true);
        if ("ended".equals(ev.get("status"))) throw ended();
        if (price == null || price.signum() < 0 || price.compareTo(new BigDecimal("99999999")) > 0) {
            throw invalid("Enter a price of 0 or more.", "أدخل سعرًا 0 أو أكثر.");
        }
        // B3 (approved 2026-11-17): bazar prices are whole pounds — no piasters.
        if (!isWhole(price)) {
            throw invalid("Use whole pounds — no piasters (for example 1840, not 1840.97).",
                "استخدم جنيهات كاملة — بدون قروش (مثلًا 1840 وليس 1840.97).");
        }
        BigDecimal base = requireVariant(tenantId, variantId);
        // U1b (approved 2026-11-24): a typed price equal to the rule's price (or Shopify's, with no rule) is not a custom
        // price — the row keeps the rule's source ('bulk' / 'default'), so a sale of it records that source, and a later
        // rule change still moves it. Only a different price is an override.
        BazarPricing.Priced ruled = BazarPricing.forVariant(base,
            (BigDecimal) ev.get("discount_pct"), (BigDecimal) ev.get("round_to"));
        String source = ruled != null && ruled.price().compareTo(price) == 0 ? ruled.source() : "override";
        jdbc.update(
            "INSERT INTO bazar_event_prices (tenant_id, event_id, variant_id, price, source, updated_by) " +
            "VALUES (?, ?, ?, ?, ?, ?) " +
            "ON CONFLICT (event_id, variant_id) DO UPDATE SET price = EXCLUDED.price, source = EXCLUDED.source, " +
            "  updated_at = now(), updated_by = EXCLUDED.updated_by",
            tenantId, eventId, variantId, price, source, actorUserId);
        return prices(tenantId, eventId);
    }

    /** Back to the rule (or the Shopify price). Refused when the variant has no Shopify price to fall back to. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public List<Map<String, Object>> clearOverride(UUID eventId, UUID variantId, UUID actorUserId) {
        UUID tenantId = requireEnabled();
        Map<String, Object> ev = event(tenantId, eventId, true);
        if ("ended".equals(ev.get("status"))) throw ended();
        BigDecimal base = requireVariant(tenantId, variantId);
        BazarPricing.Priced p = BazarPricing.forVariant(base,
            (BigDecimal) ev.get("discount_pct"), (BigDecimal) ev.get("round_to"));
        if (p == null) {
            throw new BazarException(BazarException.Code.BAZAR_NO_DEFAULT_PRICE,
                "This product has no Shopify price, so it needs its own bazar price.",
                "هذا المنتج ليس له سعر في Shopify، لذلك يحتاج إلى سعر خاص بالبازار.", HttpStatus.CONFLICT);
        }
        jdbc.update(
            "UPDATE bazar_event_prices SET price = ?, source = ?, updated_at = now(), updated_by = ? " +
            "WHERE event_id = ? AND variant_id = ? AND tenant_id = ? AND source = 'override'",
            p.price(), p.source(), actorUserId, eventId, variantId, tenantId);
        return prices(tenantId, eventId);
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> listPrices(UUID eventId) {
        UUID tenantId = requireEnabled();
        event(tenantId, eventId, false);
        return prices(tenantId, eventId);
    }

    /** A variant that joins the event (first scan-out of it) gets its non-override price row. */
    private void ensurePrice(UUID tenantId, Map<String, Object> ev, UUID variantId) {
        List<BigDecimal> base = jdbc.queryForList(
            "SELECT price FROM variants WHERE id = ? AND tenant_id = ?", BigDecimal.class, variantId, tenantId);
        if (base.isEmpty()) return;
        BazarPricing.Priced p = BazarPricing.forVariant(base.get(0),
            (BigDecimal) ev.get("discount_pct"), (BigDecimal) ev.get("round_to"));
        if (p == null) return;   // no Shopify price: listed with no price until someone sets one
        jdbc.update(
            "INSERT INTO bazar_event_prices (tenant_id, event_id, variant_id, price, source) VALUES (?, ?, ?, ?, ?) " +
            "ON CONFLICT (event_id, variant_id) DO NOTHING",
            tenantId, ev.get("id"), variantId, p.price(), p.source());
    }

    /** Variants on the event: on its transfer, or with a price row. Params: event id, tenant, event id, tenant. */
    static String eventVariantsSql() {
        return "SELECT tl.variant_id FROM transfer_lines tl JOIN bazar_events e ON e.transfer_id = tl.transfer_id " +
               "WHERE e.id = ? AND tl.tenant_id = ? " +
               "UNION SELECT bp.variant_id FROM bazar_event_prices bp WHERE bp.event_id = ? AND bp.tenant_id = ?";
    }

    /**
     * B7d-2 — the variants SHOWN for the event (price list, catalog / pick sheet, price sheet): at least one piece sent
     * on its transfer, or a price an owner / manager set by hand (an override — B7a's "a product priced mid-event gets
     * the next number"). A size with no piece sent and only an automatic price row — e.g. one taken back off the send
     * before Mark sent (its line deleted, B7d-1) — is not shown; nothing is deleted. Params: event id, tenant, event id,
     * tenant.
     */
    static String shownVariantsSql() {
        return "SELECT tl.variant_id FROM transfer_lines tl JOIN bazar_events e ON e.transfer_id = tl.transfer_id " +
               "WHERE e.id = ? AND tl.tenant_id = ? AND tl.qty_out > 0 " +
               "UNION SELECT bp.variant_id FROM bazar_event_prices bp WHERE bp.event_id = ? AND bp.tenant_id = ? " +
               "AND bp.source = 'override'";
    }

    private List<Map<String, Object>> prices(UUID tenantId, UUID eventId) {
        return jdbc.queryForList(
            "SELECT v.id AS variant_id, v.sku, v.title AS variant_title, pr.title AS product_title, " +
            "       v.price AS shopify_price, bp.price, bp.source " +
            "FROM variants v JOIN products pr ON pr.id = v.product_id " +
            "LEFT JOIN bazar_event_prices bp ON bp.variant_id = v.id AND bp.event_id = ? AND bp.tenant_id = v.tenant_id " +
            "WHERE v.tenant_id = ? AND v.id IN (" + shownVariantsSql() + ") " +
            "ORDER BY pr.title ASC, v.title ASC, v.id ASC",
            eventId, tenantId, eventId, tenantId, eventId, tenantId);
    }

    private BigDecimal requireVariant(UUID tenantId, UUID variantId) {
        List<Map<String, Object>> v = jdbc.queryForList(
            "SELECT price FROM variants WHERE id = ? AND tenant_id = ?", variantId, tenantId);
        if (v.isEmpty()) {
            throw new BazarException(BazarException.Code.BAZAR_VARIANT_NOT_FOUND,
                "Product not found.", "لم يتم العثور على المنتج.", HttpStatus.NOT_FOUND);
        }
        return (BigDecimal) v.get(0).get("price");
    }

    // ── Top-up: add pieces to a live bazar (V245) ────────────────────────────

    /**
     * Top-up (approved 2026-11-27, design B) — more pieces for a LIVE bazar after Mark sent, on its SAME transfer, one
     * batch at a time (TransferService's *BatchForBazar methods). An open batch is a list: nothing moves until
     * {@link #sendBatch}. Every batch action holds the event FOR SHARE (End event's FOR UPDATE waits; End refuses
     * while a batch is open). Owner / manager (the controller). Draft → use the normal send; ended → refused.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Map<String, Object> openBatch(UUID eventId, UUID actorUserId) {
        UUID tenantId = requireEnabled();
        Map<String, Object> ev = liveEvent(tenantId, eventId);
        UUID batchId = transfers.openSendBatchForBazar((UUID) ev.get("transfer_id"), actorUserId);
        return batchView(tenantId, batchId);
    }

    /** The open batch's list ({@code batch} null when none is open). */
    @Transactional(readOnly = true)
    public Map<String, Object> currentBatch(UUID eventId) {
        UUID tenantId = requireEnabled();
        Map<String, Object> ev = event(tenantId, eventId, false);
        List<UUID> open = jdbc.queryForList(
            "SELECT id FROM transfer_send_batches WHERE transfer_id = ? AND tenant_id = ? AND status = 'open'",
            UUID.class, ev.get("transfer_id"), tenantId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("batch", open.isEmpty() ? null : batchView(tenantId, open.get(0)));
        return out;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TransferService.ScanOutResult batchScan(UUID eventId, UUID batchId, String barcode, UUID actorUserId) {
        UUID tenantId = requireEnabled();
        Map<String, Object> ev = liveEvent(tenantId, eventId);
        return transfers.addScannedToBatchForBazar((UUID) ev.get("transfer_id"), batchId, barcode, actorUserId);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TransferService.CountResult batchAddCount(UUID eventId, UUID batchId, UUID variantId, Integer quantity,
                                                     String clientRequestId, UUID actorUserId) {
        UUID tenantId = requireEnabled();
        String crid = requestId(clientRequestId);
        Map<String, Object> ev = liveEvent(tenantId, eventId);
        if (variantId == null) throw invalid("Choose a product and size.", "اختر منتجًا ومقاسًا.");
        requireVariant(tenantId, variantId);
        TransferService.CountResult r = transfers.addCountToBatchForBazar((UUID) ev.get("transfer_id"), batchId,
            variantId, quantity == null ? 0 : quantity, actorUserId, crid);
        if (!r.success()) {
            if ("PIECES_HAVE_LABELS".equals(r.code())) throw countRefused(r);   // U1c's refusal, unchanged
            throw batchRefused(r.code(), r.messageEn(), r.messageAr(), r.available());
        }
        return r;   // U1c: a count result carries no labelled codes (only pieces without labels are listed)
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TransferService.CountResult batchRemove(UUID eventId, UUID batchId, String code, UUID variantId,
                                                   Integer quantity, String clientRequestId, UUID actorUserId) {
        UUID tenantId = requireEnabled();
        String crid = requestId(clientRequestId);
        Map<String, Object> ev = liveEvent(tenantId, eventId);
        boolean byCode = code != null && !code.isBlank();
        if (byCode == (variantId != null)) {
            throw invalid("Remove one scanned piece, or a number of one size.", "احذف قطعة ممسوحة واحدة، أو عددًا من مقاس واحد.");
        }
        TransferService.CountResult r = transfers.removeFromBatchForBazar((UUID) ev.get("transfer_id"), batchId,
            byCode ? code : null, byCode ? null : variantId, quantity == null ? 0 : quantity, actorUserId, crid);
        if (!r.success()) throw batchRefused(r.code(), r.messageEn(), r.messageAr(), r.available());
        return withLabelledCodes(tenantId, r);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Map<String, Object> discardBatch(UUID eventId, UUID batchId, UUID actorUserId) {
        UUID tenantId = requireEnabled();
        Map<String, Object> ev = liveEvent(tenantId, eventId);
        try {
            transfers.discardBatchForBazar((UUID) ev.get("transfer_id"), batchId, actorUserId);
        } catch (com.traceability.inventory.TransferException e) {
            throw new BazarException(BazarException.Code.BAZAR_BATCH_NOT_OPEN, e.messageEn(), e.messageAr(),
                HttpStatus.CONFLICT);
        }
        return detail(tenantId, eventId);
    }

    /**
     * "Send these to the bazar" — the batch's pieces join the bazar's transfer through claimAndSend, its Shopify claim
     * is written (Remove: −N at Main for exactly these pieces; Keep: nothing), and each size sent gets its price row like
     * a first scan-out ({@link #ensurePrice}: the bazar's rule, else Shopify's price). The same {@code clientRequestId}
     * again returns the first answer.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Map<String, Object> sendBatch(UUID eventId, UUID batchId, String clientRequestId, UUID actorUserId) {
        UUID tenantId = requireEnabled();
        String crid = requestId(clientRequestId);
        Map<String, Object> ev = liveEvent(tenantId, eventId);
        // U1d: a Keep ('leave') transfer — its snapshot is final — at a store where Main reconcile doesn't write: the
        // batch can't go (409 BAZAR_KEEP_UNAVAILABLE), checked before anything is claimed; nothing listed moves. The
        // same rule as Mark sent (requireKeepAvailable → MainReconcileService.writesFor). A Remove bazar is unaffected.
        requireKeepAvailable(tenantId, jdbc.queryForObject(
            "SELECT shopify_sync_mode FROM transfers WHERE id = ? AND tenant_id = ?", String.class,
            ev.get("transfer_id"), tenantId));
        TransferService.BatchSendResult r = transfers.sendBatchForBazar((UUID) ev.get("transfer_id"), batchId,
            actorUserId, crid);
        if (!r.success()) {
            if ("BATCH_PIECES_CHANGED".equals(r.code())) {
                throw new BazarException(BazarException.Code.BAZAR_BATCH_PIECES_CHANGED, r.messageEn(), r.messageAr(),
                    HttpStatus.CONFLICT, Map.of("blocked_codes", r.blockedCodes()));
            }
            throw batchRefused(r.code(), r.messageEn(), r.messageAr(), 0);
        }
        for (UUID v : r.variantIds()) ensurePrice(tenantId, ev, v);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sent", r.pieceIds().size());
        out.put("piece_ids", r.pieceIds());
        out.put("replayed", r.replayed());
        out.put("event", detail(tenantId, eventId));
        return out;
    }

    /** The event FOR SHARE, live only (draft → BAZAR_EVENT_NOT_LIVE, ended → BAZAR_EVENT_ENDED). */
    private Map<String, Object> liveEvent(UUID tenantId, UUID eventId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT id, status, location_id, transfer_id, discount_pct, round_to FROM bazar_events " +
            "WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL FOR SHARE", eventId, tenantId);
        if (rows.isEmpty()) {
            throw new BazarException(BazarException.Code.BAZAR_EVENT_NOT_FOUND,
                "Bazar not found.", "لم يتم العثور على البازار.", HttpStatus.NOT_FOUND);
        }
        Map<String, Object> ev = new LinkedHashMap<>(rows.get(0));
        if ("ended".equals(ev.get("status"))) throw ended();
        if (!"live".equals(ev.get("status"))) {
            throw new BazarException(BazarException.Code.BAZAR_EVENT_NOT_LIVE,
                "More pieces can be added once the bazar is live — before that, add them to the send.",
                "يمكن إضافة قطع أخرى بعد بدء البازار — قبل ذلك أضفها إلى الإرسال.", HttpStatus.CONFLICT);
        }
        return ev;
    }

    private static BazarException batchRefused(String code, String en, String ar, int available) {
        return switch (code == null ? "" : code) {
            case "NOT_ENOUGH_AT_MAIN" -> new BazarException(BazarException.Code.BAZAR_NOT_ENOUGH_AT_MAIN, en, ar,
                HttpStatus.CONFLICT, Map.of("available", available));
            case "NOT_ON_THIS_SEND" -> new BazarException(BazarException.Code.BAZAR_NOT_ON_SEND, en, ar,
                HttpStatus.CONFLICT, Map.of("on_send", available));
            case "TRANSFER_NOT_OPEN" -> new BazarException(BazarException.Code.BAZAR_SEND_CLOSED, en, ar, HttpStatus.CONFLICT);
            case "BATCH_NOT_OPEN" -> new BazarException(BazarException.Code.BAZAR_BATCH_NOT_OPEN, en, ar, HttpStatus.CONFLICT);
            case "BATCH_EMPTY" -> new BazarException(BazarException.Code.BAZAR_BATCH_EMPTY, en, ar, HttpStatus.CONFLICT);
            case "BATCH_NOT_FOUND" -> new BazarException(BazarException.Code.BAZAR_BATCH_NOT_FOUND, en, ar, HttpStatus.NOT_FOUND);
            case "INVALID_QUANTITY" -> invalid(en, ar);
            default -> new BazarException(BazarException.Code.BAZAR_EVENT_NOT_FOUND,
                "Bazar not found.", "لم يتم العثور على البازار.", HttpStatus.NOT_FOUND);
        };
    }

    /** One batch's list: per size (count, label codes) and the total. */
    private Map<String, Object> batchView(UUID tenantId, UUID batchId) {
        Map<String, Object> b = new LinkedHashMap<>(jdbc.queryForMap(
            "SELECT id, batch_no, status, created_at, sent_at FROM transfer_send_batches WHERE id = ? AND tenant_id = ?",
            batchId, tenantId));
        List<Map<String, Object>> lines = jdbc.queryForList(
            "SELECT i.variant_id, v.sku, v.title AS variant_title, pr.title AS product_title, COUNT(*)::int AS count, " +
            "       string_agg(p.short_code, ',' ORDER BY p.short_code) AS codes, " +
            "       MAX(i.added_at) AS last_added " +
            "FROM transfer_send_batch_items i JOIN variants v ON v.id = i.variant_id JOIN products pr ON pr.id = v.product_id " +
            "JOIN pieces p ON p.id = i.piece_id AND p.tenant_id = i.tenant_id " +
            "WHERE i.batch_id = ? AND i.tenant_id = ? AND i.removed_at IS NULL " +
            "GROUP BY i.variant_id, v.sku, v.title, pr.title ORDER BY MAX(i.added_at) DESC, i.variant_id",
            batchId, tenantId);
        int total = 0;
        List<Map<String, Object>> out = new java.util.ArrayList<>();
        for (Map<String, Object> l : lines) {
            Map<String, Object> m = new LinkedHashMap<>(l);
            m.remove("last_added");
            String codes = (String) l.get("codes");
            m.put("codes", codes == null ? List.of() : List.of(codes.split(",")));
            total += ((Number) l.get("count")).intValue();
            out.add(m);
        }
        b.put("lines", out);
        b.put("total", total);
        return b;
    }

    // ── Read ─────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list() {
        UUID tenantId = requireEnabled();
        return jdbc.queryForList(
            "SELECT e.id, e.name, e.starts_on, e.ends_on, e.status, e.location_id, l.name AS location_name, " +
            "       e.transfer_id, t.status AS transfer_status, e.created_at, " +
            // U1a: pieces still out on the transfer (neither sold, back, damaged nor lost) — "finish the event".
            "       (SELECT COUNT(*) FROM transfer_pieces tp WHERE tp.transfer_id = t.id AND tp.tenant_id = t.tenant_id " +
            "          AND tp.outcome IS NULL)::int AS pieces_out " +
            "FROM bazar_events e JOIN locations l ON l.id = e.location_id JOIN transfers t ON t.id = e.transfer_id " +
            "WHERE e.tenant_id = ? AND e.deleted_at IS NULL ORDER BY e.created_at DESC, e.id DESC", tenantId);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> get(UUID eventId) {
        UUID tenantId = requireEnabled();
        event(tenantId, eventId, false);
        return detail(tenantId, eventId);
    }

    private Map<String, Object> detail(UUID tenantId, UUID eventId) {
        Map<String, Object> out = new LinkedHashMap<>(jdbc.queryForMap(
            "SELECT e.id, e.name, e.starts_on, e.ends_on, e.status, e.location_id, l.name AS location_name, " +
            "       e.transfer_id, t.status AS transfer_status, t.sent_at AS transfer_sent_at, " +
            "       t.shopify_sync_mode AS transfer_shopify_sync_mode, l.shopify_sync_mode AS location_shopify_sync_mode, " +
            "       COALESCE(t.shopify_sync_mode, l.shopify_sync_mode) AS online_stock, " +
            "       (e.status <> 'draft' OR t.status <> 'preparing') AS online_stock_locked, " +
            "       e.payment_methods, e.seller_roles, e.discount_pct, e.round_to, " +
            "       e.created_by, e.created_at, e.started_at, e.started_by, e.ended_at " +
            "FROM bazar_events e JOIN locations l ON l.id = e.location_id JOIN transfers t ON t.id = e.transfer_id " +
            "WHERE e.id = ? AND e.tenant_id = ? AND e.deleted_at IS NULL", eventId, tenantId));
        out.put("payment_methods", toList(out.get("payment_methods")));
        out.put("seller_roles", toList(out.get("seller_roles")));
        // Counts from the transfer's pieces (sold = pieces sold at the bazar, B2 — transfer_pieces outcome 'sold').
        Map<String, Object> c = jdbc.queryForMap(
            "SELECT COUNT(*) AS sent, " +
            "       COUNT(*) FILTER (WHERE outcome IS NULL) AS at_bazar, " +
            "       COUNT(*) FILTER (WHERE outcome = 'sold') AS sold, " +
            "       COUNT(*) FILTER (WHERE outcome IN ('returned_good', 'condemned')) AS back, " +
            "       COUNT(*) FILTER (WHERE outcome = 'lost') AS lost " +
            "FROM transfer_pieces WHERE transfer_id = ? AND tenant_id = ?", out.get("transfer_id"), tenantId);
        Map<String, Object> counts = new LinkedHashMap<>();
        for (String k : List.of("sent", "at_bazar", "sold", "back", "lost")) {
            counts.put(k, ((Number) c.get(k)).intValue());
        }
        out.put("counts", counts);
        // Top-up (V245): the sends — the first (batch 1, Mark sent) and every top-up batch sent since — and the batch
        // still being listed, if any.
        List<Map<String, Object>> batches = new java.util.ArrayList<>();
        if (out.get("transfer_sent_at") != null) {
            Map<String, Object> first = new LinkedHashMap<>();
            first.put("batch_no", 1);
            first.put("sent_at", out.get("transfer_sent_at"));
            first.put("pieces", jdbc.queryForObject("SELECT COUNT(*)::int FROM transfer_pieces WHERE transfer_id = ? " +
                "AND tenant_id = ? AND batch_id IS NULL", Integer.class, out.get("transfer_id"), tenantId));
            batches.add(first);
            batches.addAll(jdbc.queryForList(
                "SELECT b.batch_no, b.sent_at, (SELECT COUNT(*)::int FROM transfer_pieces tp WHERE tp.batch_id = b.id " +
                "  AND tp.tenant_id = b.tenant_id) AS pieces " +
                "FROM transfer_send_batches b WHERE b.transfer_id = ? AND b.tenant_id = ? AND b.status = 'sent' " +
                "ORDER BY b.batch_no", out.get("transfer_id"), tenantId));
        }
        out.put("batches", batches);
        List<Map<String, Object>> open = jdbc.queryForList(
            "SELECT b.id, b.batch_no, (SELECT COUNT(*)::int FROM transfer_send_batch_items i WHERE i.batch_id = b.id " +
            "  AND i.tenant_id = b.tenant_id AND i.removed_at IS NULL) AS pieces " +
            "FROM transfer_send_batches b WHERE b.transfer_id = ? AND b.tenant_id = ? AND b.status = 'open'",
            out.get("transfer_id"), tenantId);
        out.put("open_batch", open.isEmpty() ? null : open.get(0));
        // Sizes shown for the bazar with no price yet ("N sizes have no price · Set prices").
        out.put("no_price_count", jdbc.queryForObject(
            "SELECT COUNT(*)::int FROM variants v " +
            "LEFT JOIN bazar_event_prices bp ON bp.variant_id = v.id AND bp.event_id = ? AND bp.tenant_id = v.tenant_id " +
            "WHERE v.tenant_id = ? AND bp.price IS NULL AND v.id IN (" + shownVariantsSql() + ")",
            Integer.class, eventId, tenantId, eventId, tenantId, eventId, tenantId));
        // U1b: Delete is offered only for a draft whose transfer is preparing and never had a piece scanned out.
        out.put("deletable", "draft".equals(out.get("status")) && "preparing".equals(out.get("transfer_status"))
            && Boolean.FALSE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM transfer_pieces tp WHERE tp.transfer_id = ? AND tp.tenant_id = ?) " +
                "    OR EXISTS (SELECT 1 FROM piece_events pe WHERE pe.tenant_id = ? " +
                "      AND pe.event_type IN ('transferred_out', 'removed_from_transfer') AND pe.metadata->>'transfer_id' = ?)",
                Boolean.class, out.get("transfer_id"), tenantId, tenantId, out.get("transfer_id").toString())));
        // B2: today's (Africa/Cairo) takings by payment method.
        @SuppressWarnings("unchecked")
        List<String> methods = (List<String>) out.get("payment_methods");
        out.put("today", BazarSaleService.today(jdbc, tenantId, eventId, methods));
        // B3: the whole event — money that moved (payments − refunds) and revenue (sales − returns).
        out.put("totals", BazarSaleService.summary(jdbc, tenantId, eventId, methods, false));
        // U1d: whether this store may choose Keep showing online (Main reconcile writes for it).
        out.put("keep_available", keepAvailable(tenantId));
        return out;
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private UUID requireEnabled() {
        UUID tenantId = TenantContext.require();
        if (!Bazar.enabled(jdbc, tenantId)) {
            throw new BazarException(BazarException.Code.BAZAR_NOT_ENABLED,
                "Not found.", "غير موجود.", HttpStatus.NOT_FOUND);
        }
        return tenantId;
    }

    private Map<String, Object> event(UUID tenantId, UUID eventId, boolean forUpdate) {
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT id, status, location_id, transfer_id, discount_pct, round_to FROM bazar_events " +
            "WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL" + (forUpdate ? " FOR UPDATE" : ""), eventId, tenantId);
        if (rows.isEmpty()) {
            throw new BazarException(BazarException.Code.BAZAR_EVENT_NOT_FOUND,
                "Bazar not found.", "لم يتم العثور على البازار.", HttpStatus.NOT_FOUND);
        }
        return new LinkedHashMap<>(rows.get(0));
    }

    private static void validateRule(BigDecimal discountPct, BigDecimal roundTo) {
        if (discountPct != null && (discountPct.signum() <= 0 || discountPct.compareTo(BigDecimal.valueOf(100)) >= 0
                || discountPct.scale() > 2)) {
            throw invalid("The discount must be more than 0% and less than 100%.",
                "يجب أن يكون الخصم أكثر من 0% وأقل من 100%.");
        }
        if (roundTo != null && (roundTo.compareTo(BigDecimal.ONE) < 0 || !isWhole(roundTo))) {
            throw invalid("Round to a whole number of pounds, 1 or more.",
                "قرّب إلى عدد صحيح من الجنيهات، 1 أو أكثر.");
        }
    }

    /** 1840 / 1840.00 → true; 1840.97 / 0.5 → false. */
    static boolean isWhole(BigDecimal v) {
        return v.signum() == 0 || v.stripTrailingZeros().scale() <= 0;
    }

    private static String[] subset(List<String> given, List<String> dflt, Set<String> allowed, String en, String ar) {
        List<String> v = given == null ? dflt : given;
        if (v.isEmpty() || !allowed.containsAll(v)) throw invalid(en, ar);
        return v.stream().distinct().toArray(String[]::new);
    }

    private static String pgArray(String[] values) {
        return "{" + String.join(",", values) + "}";   // values are from a fixed allow-list, no quoting needed
    }

    private static List<String> toList(Object pgArray) {
        try {
            if (pgArray instanceof java.sql.Array a) return List.of((String[]) a.getArray());
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
        return List.of();
    }

    private static BazarException invalid(String en, String ar) {
        return new BazarException(BazarException.Code.BAZAR_INVALID_INPUT, en, ar, HttpStatus.BAD_REQUEST);
    }

    private static BazarException notDraft() {
        return new BazarException(BazarException.Code.BAZAR_EVENT_NOT_DRAFT,
            "This bazar has already started.", "هذا البازار بدأ بالفعل.", HttpStatus.CONFLICT);
    }

    private static BazarException ended() {
        return new BazarException(BazarException.Code.BAZAR_EVENT_ENDED,
            "This bazar has ended.", "انتهى هذا البازار.", HttpStatus.CONFLICT);
    }
}
