package com.traceability.inventory;

import com.traceability.identity.CustomUserDetails;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Pick/pack fulfill flow (FR-8 + FR-9 core + FR-9.6 AWB scan).
 *
 * Access:
 *   OWNER / MANAGER — all operations including lock release of any order
 *   WORKER          — queue, lock own order, scan, unscan, complete, link AWB
 */
@RestController
@RequestMapping("/api/v1/fulfill")
public class FulfillController {

    private final FulfillService      svc;
    private final ShipmentLinkService linkSvc;

    public FulfillController(FulfillService svc, ShipmentLinkService linkSvc) {
        this.svc     = svc;
        this.linkSvc = linkSvc;
    }

    @GetMapping("/queue")
    @PreAuthorize("isAuthenticated()")
    public List<Map<String, Object>> getQueue() {
        return svc.getQueue();
    }

    /** Pick &amp; Pack empty state — open orders held out of the queue only for lack of a Bosta waybill. */
    @GetMapping("/queue/awaiting-waybill-count")
    @PreAuthorize("isAuthenticated()")
    public Map<String, Integer> awaitingWaybillCount() {
        return Map.of("count", svc.getAwaitingWaybillCount());
    }

    /**
     * S3c — "Waiting for release": Shopify-native exchanges whose replacement is kept aside but which Shopify hasn't
     * released for fulfilment yet. Beside the queue, never in it.
     */
    @GetMapping("/waiting-for-release")
    @PreAuthorize("isAuthenticated()")
    public List<Map<String, Object>> waitingForRelease() {
        return svc.getWaitingForRelease();
    }

    /** FR-8.7 — read-only consolidated gather list across all ready_to_pick orders. */
    /** 2026-11-16 — unmapped Bosta exchanges of pre-connect orders ({@link FulfillService#EXCHANGES_TO_MAP_SQL}). */
    @GetMapping("/exchanges-to-map")
    @PreAuthorize("isAuthenticated()")
    public java.util.List<java.util.Map<String, Object>> exchangesToMap() {
        return svc.getExchangesToMap();
    }

    @GetMapping("/gather")
    @PreAuthorize("isAuthenticated()")
    public FulfillService.GatherListResponse gather(
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) UUID batchId) {
        return svc.getGatherList(limit, batchId);
    }

    @GetMapping("/{orderId}")
    @PreAuthorize("isAuthenticated()")
    public Map<String, Object> getOrder(@PathVariable UUID orderId) {
        return svc.getOrder(orderId);
    }

    @PostMapping("/{orderId}/lock")
    @PreAuthorize("isAuthenticated()")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void lock(@PathVariable UUID orderId,
                     @AuthenticationPrincipal CustomUserDetails principal) {
        svc.lockOrder(orderId, principal.userId());
    }

    @DeleteMapping("/{orderId}/lock")
    @PreAuthorize("isAuthenticated()")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void release(@PathVariable UUID orderId,
                        @AuthenticationPrincipal CustomUserDetails principal) {
        boolean isManager = principal.getAuthorities().stream()
            .anyMatch(a -> a.getAuthority().equals("ROLE_OWNER")
                        || a.getAuthority().equals("ROLE_MANAGER"));
        svc.releaseOrder(orderId, principal.userId(), isManager);
    }

    @PostMapping("/{orderId}/scan")
    @PreAuthorize("isAuthenticated()")
    public FulfillService.ScanResult scan(
            @PathVariable UUID orderId,
            @RequestBody ScanRequest req,
            @AuthenticationPrincipal CustomUserDetails principal) {
        return svc.scan(orderId, req.barcode(), principal.userId(), req.orderItemId());
    }

    @DeleteMapping("/{orderId}/scan/{pieceId}")
    @PreAuthorize("isAuthenticated()")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void unscan(@PathVariable UUID orderId,
                       @PathVariable String pieceId,
                       @AuthenticationPrincipal CustomUserDetails principal) {
        svc.unscan(orderId, pieceId, principal.userId());
    }

    @PostMapping("/{orderId}/complete")
    @PreAuthorize("isAuthenticated()")
    public Map<String, Object> complete(
            @PathVariable UUID orderId,
            @AuthenticationPrincipal CustomUserDetails principal) {
        int packed = svc.complete(orderId, principal.userId());
        return Map.of("packedPieces", packed);
    }

    /** FR-9.6 — AWB scan at pack: link a plugin-printed tracking number to the packed order. */
    @PostMapping("/{orderId}/link")
    @PreAuthorize("isAuthenticated()")
    public Map<String, Object> linkAwb(
            @PathVariable UUID orderId,
            @RequestBody AwbLinkRequest req,
            @AuthenticationPrincipal CustomUserDetails principal) {
        return linkSvc.linkByAwbScan(orderId, req.trackingNumber(), principal.userId());
    }

    /** FR-9.10 — Toggle self-pickup flag (manual before picking; blocked post-complete). */
    @PatchMapping("/{orderId}/self-pickup")
    @PreAuthorize("isAuthenticated()")
    @org.springframework.web.bind.annotation.ResponseStatus(HttpStatus.NO_CONTENT)
    public void setSelfPickup(
            @PathVariable UUID orderId,
            @RequestBody SelfPickupRequest req) {
        svc.setSelfPickup(orderId, req.selfPickup());
    }

    /**
     * FR-9.9b — Convert a packed or awaiting-pickup order to the self-pickup path.
     * Reason is mandatory. For awaiting_pickup orders, cancels at Bosta first
     * (requires FR-4.6 cancelDelivery — see Item 3 STOP note in FR-9 build task).
     */
    @PostMapping("/{orderId}/convert-to-self-pickup")
    @PreAuthorize("hasAnyRole('OWNER', 'MANAGER')")
    @org.springframework.web.bind.annotation.ResponseStatus(HttpStatus.NO_CONTENT)
    public void convertToSelfPickup(
            @PathVariable UUID orderId,
            @RequestBody ConvertToSelfPickupRequest req,
            @AuthenticationPrincipal CustomUserDetails principal) {
        svc.convertToSelfPickup(orderId, req.reason(), principal.userId());
    }

    /** FR-9.11 — Confirm customer collection at the counter (self-pickup handover). */
    @PostMapping("/{orderId}/handover")
    @PreAuthorize("isAuthenticated()")
    public Map<String, Object> handover(
            @PathVariable UUID orderId,
            @AuthenticationPrincipal CustomUserDetails principal) {
        int count = svc.handover(orderId, principal.userId());
        return Map.of("deliveredPieces", count, "orderStatus", "delivered");
    }

    /** FR-9.12/9.13 — Cancel order (pre-pack auto-release or post-pack guided unpack). */
    @PostMapping("/{orderId}/cancel")
    @PreAuthorize("hasAnyRole('OWNER','MANAGER')")
    public org.springframework.http.ResponseEntity<FulfillService.CancelResult> cancelOrder(
            @PathVariable UUID orderId,
            @AuthenticationPrincipal CustomUserDetails principal) {
        FulfillService.CancelResult result = svc.cancelOrder(orderId, principal.userId());
        int httpStatus = "cancel_requested".equals(result.status()) ? 202 : 200;
        return org.springframework.http.ResponseEntity.status(httpStatus).body(result);
    }

    /** FR-7.4 — Manually hold an order with a required reason. */
    @PostMapping("/{orderId}/hold")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAnyRole('OWNER', 'MANAGER')")
    public void holdOrder(@PathVariable UUID orderId,
                          @RequestBody HoldRequest req,
                          @AuthenticationPrincipal CustomUserDetails principal) {
        svc.holdOrder(orderId, principal.userId(), req.reason());
    }

    /** FR-7.4 / FR-7.8a — Release a hold (manual or blocked-customer). */
    @PostMapping("/{orderId}/release-hold")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAnyRole('OWNER', 'MANAGER')")
    public void releaseHold(@PathVariable UUID orderId,
                            @AuthenticationPrincipal CustomUserDetails principal) {
        svc.releaseHold(orderId, principal.userId());
    }

    /** FR-7.5 — Update COD amount (only while order is new / ready_to_pick). */
    @PatchMapping("/{orderId}/cod")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAnyRole('OWNER', 'MANAGER')")
    public void updateCod(@PathVariable UUID orderId,
                          @RequestBody CodUpdateRequest req,
                          @AuthenticationPrincipal CustomUserDetails principal) {
        svc.updateCod(orderId, principal.userId(), req.amount());
    }

    /** Guided unpack: physically remove one packed piece for a post-pack cancellation. */
    @PostMapping("/{orderId}/unpack/{pieceId}")
    @PreAuthorize("isAuthenticated()")
    public FulfillService.UnpackResult unpackPiece(
            @PathVariable UUID orderId,
            @PathVariable String pieceId,
            @AuthenticationPrincipal CustomUserDetails principal) {
        return svc.unpackPiece(orderId, pieceId, principal.userId());
    }

    /** orderItemId: optional — the highlighted line (flexible labeling slice 4; used only when a label is bound). */
    /**
     * Unpack-order S3 (approved 2026-10-31) — unpack a whole packed order that is still in the warehouse and put it
     * back to be packed again (not cancelled). Owner / manager only; repacking is the normal scan / complete.
     */
    @PostMapping("/{orderId}/unpack-order")
    @PreAuthorize("hasAnyRole('OWNER','MANAGER','WORKER')")
    public FulfillService.UnpackOrderResult unpackOrder(
            @PathVariable UUID orderId,
            @RequestBody(required = false) UnpackOrderRequest req,
            @AuthenticationPrincipal CustomUserDetails principal) {
        // ClickUp 123ru7v2cc2: a worker only for an order that needs a repack (checked in the service, 403 otherwise).
        return svc.unpackOrder(orderId, principal.userId(),
            req != null ? req.reason() : null, req != null ? req.note() : null,
            "worker".equalsIgnoreCase(principal.role()));
    }

    public record UnpackOrderRequest(String reason, String note) {}
    public record ScanRequest(String barcode, UUID orderItemId) {}
    public record AwbLinkRequest(String trackingNumber) {}
    public record SelfPickupRequest(boolean selfPickup) {}
    public record ConvertToSelfPickupRequest(String reason) {}
    public record HoldRequest(String reason) {}
    public record CodUpdateRequest(java.math.BigDecimal amount) {}
}
