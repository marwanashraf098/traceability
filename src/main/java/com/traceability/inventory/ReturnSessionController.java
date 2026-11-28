package com.traceability.inventory;

import com.traceability.identity.CustomUserDetails;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.time.Instant;
import java.util.*;

/** FR-24: session-based returns rebuild — see ReturnSessionService for the model. */
@RestController
@RequestMapping("/api/v1/returns")
public class ReturnSessionController {

    private final ReturnSessionService sessionService;
    private final LabelService         labelService;
    private final ShipmentLinkService  shipmentLinkService;
    private final PhoneScanSource      phoneScanSource;

    public ReturnSessionController(ReturnSessionService sessionService, LabelService labelService,
                                   ShipmentLinkService shipmentLinkService, PhoneScanSource phoneScanSource) {
        this.sessionService      = sessionService;
        this.labelService        = labelService;
        this.shipmentLinkService = shipmentLinkService;
        this.phoneScanSource     = phoneScanSource;
    }

    // ── Courier returns awaiting scan ─────────────────────────────────────────

    /**
     * Courier (CRP) return parcels Bosta reports back at the warehouse that nobody has
     * scanned yet — see ShipmentLinkService.RETURN_LEG_AWAITING_SCAN_SQL. Same role gate
     * as opening a session (isAuthenticated: owner, manager, worker) since this is what a
     * worker needs to know before starting one; carries no customer PII.
     */
    @GetMapping("/awaiting-scan")
    @PreAuthorize("isAuthenticated()")
    public Map<String, Object> awaitingScan() {
        return shipmentLinkService.awaitingScan();
    }

    // ── Sessions ──────────────────────────────────────────────────────────────

    @PostMapping("/sessions")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<Map<String, Object>> createSession(
            @RequestBody CreateSessionRequest req,
            @AuthenticationPrincipal CustomUserDetails principal) {
        try {
            UUID id = sessionService.createSession(req.note(), principal.userId());
            return ResponseEntity.status(HttpStatus.CREATED).body(Map.of("sessionId", id.toString()));
        } catch (DuplicateKeyException e) {
            Map<String, Object> existing = sessionService.getOpenSessionSummary();
            Map<String, Object> details = existing == null ? Map.of() : Map.of(
                "sessionId",  existing.get("id").toString(),
                "openedAt",   existing.get("opened_at").toString(),
                "pieceCount", existing.get("piece_count"));
            throw new ReturnSessionException(ReturnSessionException.Code.SESSION_ALREADY_OPEN,
                "An open return session already exists",
                "توجد بالفعل جلسة إرجاع مفتوحة",
                HttpStatus.CONFLICT, details);
        }
    }

    @DeleteMapping("/sessions/{sessionId}")
    @PreAuthorize("hasAnyRole('OWNER','MANAGER')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void abandon(@PathVariable UUID sessionId, @AuthenticationPrincipal CustomUserDetails principal) {
        sessionService.abandon(sessionId, principal.userId());
    }

    @GetMapping("/sessions")
    @PreAuthorize("hasAnyRole('OWNER','MANAGER')")
    public Map<String, Object> listSessions(
            @RequestParam(defaultValue = "0")  int page,
            @RequestParam(defaultValue = "50") int size) {
        return sessionService.listSessions(page, size);
    }

    @GetMapping("/sessions/{sessionId}")
    @PreAuthorize("isAuthenticated()")
    public Map<String, Object> getSession(@PathVariable UUID sessionId) {
        return sessionService.getSession(sessionId);
    }

    /**
     * returns-expected-back (2026-10-19): a worker may close too — the service already refuses a close
     * while any item still needs a decision (409 SESSION_CLOSE_BLOCKED), so a worker closes only
     * once every item is graded. Owner / manager unchanged.
     */
    @PostMapping("/sessions/{sessionId}/close")
    @PreAuthorize("hasAnyRole('OWNER','MANAGER','WORKER')")
    public Map<String, Object> close(@PathVariable UUID sessionId,
                                     @AuthenticationPrincipal CustomUserDetails principal) {
        return sessionService.close(sessionId, principal.userId());
    }

    // ── Untracked courier-return parcels (Step 5) ────────────────────────────

    /**
     * Mark a courier-return parcel received when Traced never tracked its order (no labels to
     * scan). Same role gate as scanning (isAuthenticated: owner, manager, worker). Creates or
     * moves no pieces and writes nothing to Shopify — see ReturnSessionService.markReceived().
     */
    @PostMapping("/sessions/{sessionId}/parcels/{shipmentId}/mark-received")
    @PreAuthorize("isAuthenticated()")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void markReceived(@PathVariable UUID sessionId, @PathVariable UUID shipmentId,
                             @AuthenticationPrincipal CustomUserDetails principal) {
        sessionService.markReceived(sessionId, shipmentId, principal.userId());
    }

    @PostMapping("/sessions/{sessionId}/parcels/{shipmentId}/undo-mark-received")
    @PreAuthorize("isAuthenticated()")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void undoMarkReceived(@PathVariable UUID sessionId, @PathVariable UUID shipmentId,
                                 @AuthenticationPrincipal CustomUserDetails principal) {
        sessionService.undoMarkReceived(sessionId, shipmentId, principal.userId());
    }

    // ── Untracked order lines on a parcel, one row per unit (Issue 1, V154) ──

    public record UnitRequest(UUID orderItemId, Integer unitNo, String condition) {}

    /**
     * One unit of an untracked order line came back in a parcel scanned in this session (a courier
     * return or a returned-to-sender leg no request holds). Same role gate as scanning (owner,
     * manager, worker). No piece, no stock, no Shopify — see ReturnSessionService.unitArrived().
     */
    @PostMapping("/sessions/{sessionId}/parcels/{shipmentId}/units/arrived")
    @PreAuthorize("isAuthenticated()")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void unitArrived(@PathVariable UUID sessionId, @PathVariable UUID shipmentId,
                            @RequestBody UnitRequest body,
                            @AuthenticationPrincipal CustomUserDetails principal) {
        requireUnit(body);
        sessionService.unitArrived(sessionId, shipmentId, body.orderItemId(), body.unitNo(), body.condition(),
            principal.userId());
    }

    @PostMapping("/sessions/{sessionId}/parcels/{shipmentId}/units/arrived/undo")
    @PreAuthorize("isAuthenticated()")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void undoUnitArrived(@PathVariable UUID sessionId, @PathVariable UUID shipmentId,
                                @RequestBody UnitRequest body,
                                @AuthenticationPrincipal CustomUserDetails principal) {
        requireUnit(body);
        sessionService.undoUnitArrived(sessionId, shipmentId, body.orderItemId(), body.unitNo(), principal.userId());
    }

    private static void requireUnit(UnitRequest body) {
        if (body == null || body.orderItemId() == null || body.unitNo() == null || body.unitNo() < 1) {
            throw new org.springframework.web.server.ResponseStatusException(HttpStatus.BAD_REQUEST,
                "orderItemId and unitNo are required");
        }
    }

    // ── Untracked request items (Step 6a) ────────────────────────────────────

    public record ItemArrivedRequest(String condition) {}

    /**
     * An untracked item of a return request arrived in a parcel scanned in this session. Same role
     * gate as scanning (owner, manager, worker). No piece, no stock, no Shopify — see
     * ReturnSessionService.requestItemArrived().
     */
    @PostMapping("/sessions/{sessionId}/request-items/{itemId}/arrived")
    @PreAuthorize("isAuthenticated()")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void requestItemArrived(@PathVariable UUID sessionId, @PathVariable UUID itemId,
                                   @RequestBody(required = false) ItemArrivedRequest body,
                                   @AuthenticationPrincipal CustomUserDetails principal) {
        sessionService.requestItemArrived(sessionId, itemId, body == null ? null : body.condition(), principal.userId());
    }

    @PostMapping("/sessions/{sessionId}/request-items/{itemId}/arrived/undo")
    @PreAuthorize("isAuthenticated()")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void undoRequestItemArrived(@PathVariable UUID sessionId, @PathVariable UUID itemId,
                                       @AuthenticationPrincipal CustomUserDetails principal) {
        sessionService.undoRequestItemArrived(sessionId, itemId, principal.userId());
    }

    // ── Scan / disposition ───────────────────────────────────────────────────

    @PostMapping("/sessions/{sessionId}/scan")
    @PreAuthorize("isAuthenticated()")
    public Map<String, Object> scan(
            @PathVariable UUID sessionId,
            @RequestBody ScanRequest req,
            @AuthenticationPrincipal CustomUserDetails principal) {
        // Q2: 'phone' only when the relay event verifies as the caller's own (PhoneScanSource).
        boolean viaPhone = phoneScanSource.isPhone(req.relayEventId(), req.scan(), principal.userId());
        return sessionService.scan(sessionId, req.scan(), req.locationId(), principal.userId(), viaPhone);
    }

    /**
     * returns-expected-back (approved 2026-10-19; reverses part of 14e4a8f): a worker may restock or
     * mark damaged (Traced roles only — never the embedded app's principal); mismatch stays owner / manager — enforced in the service (403 NEEDS_MANAGER).
     */
    @PostMapping("/sessions/{sessionId}/items/{pieceId}/disposition")
    @PreAuthorize("hasAnyRole('OWNER','MANAGER','WORKER')")
    public Map<String, Object> disposition(
            @PathVariable UUID sessionId,
            @PathVariable String pieceId,
            @RequestBody DispositionRequest req,
            @AuthenticationPrincipal CustomUserDetails principal) {
        // S5: a confirmed restock ("Restock it anyway?") goes through its own entry; everything else is unchanged.
        if (req.confirmedRestock()) {
            return sessionService.restockConfirmed(sessionId, pieceId, req.locationId(), principal.userId(), principal.role());
        }
        return sessionService.disposition(
            sessionId, pieceId, req.disposition(), req.reason(), req.locationId(), principal.userId(),
            principal.role());
    }

    // ── V247: "this label is that unit" ──────────────────────────────────────

    public record LinkUnitRequest(UUID shipmentId, UUID orderItemId, Integer unitNo, String condition) {}

    /**
     * Link the scanned (unexpected) piece to an untracked unit on a parcel scanned in this session — same variant only.
     * Any session user on a pending item while the session is open; owner / manager on a needs-review item (the
     * session may be closed) — the service checks the role. See ReturnSessionService.linkUnit().
     */
    @PostMapping("/sessions/{sessionId}/items/{pieceId}/link-unit")
    @PreAuthorize("hasAnyRole('OWNER','MANAGER','WORKER')")
    public Map<String, Object> linkUnit(@PathVariable UUID sessionId, @PathVariable String pieceId,
                                        @RequestBody LinkUnitRequest body,
                                        @AuthenticationPrincipal CustomUserDetails principal) {
        if (body == null || body.shipmentId() == null || body.orderItemId() == null
                || body.unitNo() == null || body.unitNo() < 1) {
            throw new org.springframework.web.server.ResponseStatusException(HttpStatus.BAD_REQUEST,
                "shipmentId, orderItemId and unitNo are required");
        }
        return sessionService.linkUnit(sessionId, pieceId, body.shipmentId(), body.orderItemId(), body.unitNo(),
            body.condition(), principal.userId(), principal.role());
    }

    /** Undo a sellable link made in this (open) session. */
    @PostMapping("/sessions/{sessionId}/items/{pieceId}/link-unit/undo")
    @PreAuthorize("hasAnyRole('OWNER','MANAGER','WORKER')")
    public Map<String, Object> undoLinkUnit(@PathVariable UUID sessionId, @PathVariable String pieceId,
                                            @AuthenticationPrincipal CustomUserDetails principal) {
        return sessionService.undoLinkUnit(sessionId, pieceId, principal.userId());
    }

    // ── Reprint (any status — separate surface from the piece-level /pieces/{id}/label below) ──
    // Intake reprint is a DELIBERATE worker action (confirmed 2026-10-19, returns-expected-back): a
    // torn / missing sticker is found while unpacking, by whoever is unpacking. Still audited as
    // piece_events 'label_reprinted' with the caller as actor. Both returns reprint endpoints stay
    // isAuthenticated(); Lookup's POST /pieces/{id}/label/reprint stays owner / manager.

    @PostMapping("/sessions/{sessionId}/pieces/{pieceId}/reprint-label")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<byte[]> reprintLabel(
            @PathVariable UUID sessionId,
            @PathVariable String pieceId,
            @RequestParam(required = false) Float widthMm,
            @RequestParam(required = false) Float heightMm,
            @AuthenticationPrincipal CustomUserDetails principal) throws IOException {
        // The event is recorded only after the PDF rendered, in one transaction (slice 5 fix — it used to be
        // recorded first, in a separate call, so a failed print left a label_reprinted event behind).
        byte[] pdf = sessionService.reprintLabel(sessionId, pieceId, principal.userId(),
            () -> labelService.generatePieceLabel(pieceId, widthMm, heightMm));
        return ResponseEntity.ok()
            .contentType(MediaType.APPLICATION_PDF)
            .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=\"" + pieceId + ".pdf\"")
            .body(pdf);
    }

    // ── Pre-existing, untouched (FR-12 change 3) — old single-piece gated reprint ──

    /**
     * Requires piece to be in return_pending_inspection or damaged. The gate is kept exactly as it
     * was — not widened, not merged with the new reprint-label surface above (see
     * ReturnSessionService.validateAndRecordReprint()'s javadoc for why). Since 2026-10-25 the PDF
     * renders before the event is recorded (ReturnSessionService.reprintGated).
     */
    @GetMapping("/pieces/{pieceId}/label")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<byte[]> reprintPieceLabelGated(
            @PathVariable String pieceId,
            @RequestParam(required = false) Float widthMm,
            @RequestParam(required = false) Float heightMm,
            @AuthenticationPrincipal CustomUserDetails principal) throws IOException {
        // The gate is unchanged; only the order is: the PDF renders first and the event is recorded after it, in one
        // transaction (slice 5 fix), so a failed or refused print never leaves a label_reprinted event.
        byte[] pdf = sessionService.reprintGated(pieceId, principal.userId(),
            () -> labelService.generatePieceLabel(pieceId, widthMm, heightMm));
        return ResponseEntity.ok()
            .contentType(MediaType.APPLICATION_PDF)
            .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=\"" + pieceId + ".pdf\"")
            .body(pdf);
    }

    // ── Analytics ─────────────────────────────────────────────────────────────

    @GetMapping("/analytics")
    @PreAuthorize("hasAnyRole('OWNER','MANAGER')")
    public Map<String, Object> analytics(
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to) {
        return sessionService.analytics(
            from == null ? null : Instant.parse(from),
            to   == null ? null : Instant.parse(to));
    }

    // ── Request records ───────────────────────────────────────────────────────

    public record CreateSessionRequest(String note) {}
    /** relayEventId: optional — the phone relay event this scan arrived as (Q2); never trusted as-is. */
    public record ScanRequest(String scan, UUID locationId, UUID relayEventId) {}
    public record DispositionRequest(String disposition, String reason, UUID locationId, Boolean confirm) {
        /** S5: the worker confirmed a restock ("Restock it anyway?") — routed to ReturnSessionService.restockConfirmed. */
        boolean confirmedRestock() { return Boolean.TRUE.equals(confirm) && "restock".equals(disposition); }
    }
}
