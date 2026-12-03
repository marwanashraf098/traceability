package com.traceability.inventory;

import com.traceability.identity.CustomUserDetails;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Receiving session management and label PDF endpoints.
 *
 * Access:
 *   OWNER / MANAGER — always allowed (receiving is an inventory-management operation).
 *   WORKER          — only if tenant.worker_receiving_enabled = true (FR-2.5a stub).
 *                     Full guard deferred; worker endpoints return 403 until the
 *                     toggle is implemented in tenant settings (Day 9+).
 */
@RestController
@RequestMapping("/api/v1/receiving")
public class ReceivingController {

    private final ReceivingService receiving;
    private final LabelService     labels;

    public ReceivingController(ReceivingService receiving, LabelService labels) {
        this.receiving = receiving;
        this.labels    = labels;
    }

    // ── Sessions ──────────────────────────────────────────────────────────────

    @PostMapping("/sessions")
    @PreAuthorize("hasAnyRole('OWNER','MANAGER')")
    public ResponseEntity<Map<String, Object>> createSession(
            @RequestBody CreateSessionRequest req,
            @AuthenticationPrincipal CustomUserDetails principal) {
        UUID sessionId = receiving.createSession(
            principal.userId(),
            req.locationId() != null ? UUID.fromString(req.locationId()) : null,
            req.reference(), req.supplierName(), req.note(), req.mode(),
            req.labelRunId() != null ? UUID.fromString(req.labelRunId()) : null);
        return ResponseEntity.status(HttpStatus.CREATED)
            .body(Map.of("sessionId", sessionId.toString()));
    }

    @GetMapping("/sessions")
    @PreAuthorize("hasAnyRole('OWNER','MANAGER')")
    public List<Map<String, Object>> listSessions() {
        return receiving.listSessions();
    }

    @GetMapping("/sessions/{sessionId}")
    @PreAuthorize("hasAnyRole('OWNER','MANAGER')")
    public Map<String, Object> getSession(@PathVariable UUID sessionId) {
        return receiving.getSession(sessionId);
    }

    /** S1b: the return a Receiving line can bring back (from a Return To Receive alert) and its Shopify warning. */
    @GetMapping("/return-source")
    @PreAuthorize("hasAnyRole('OWNER','MANAGER')")
    public Map<String, Object> returnSource(@RequestParam String key) {
        return receiving.returnSourcePreview(key);
    }

    // ── Lines ─────────────────────────────────────────────────────────────────

    @PostMapping("/sessions/{sessionId}/lines")
    @PreAuthorize("hasAnyRole('OWNER','MANAGER')")
    public ResponseEntity<Map<String, Object>> addLine(
            @PathVariable UUID sessionId,
            @RequestBody AddLineRequest req) {
        UUID lineId = receiving.addLine(sessionId, UUID.fromString(req.variantId()), req.quantity(), req.returnSource());
        // Kashier S6b — a warning only (present when the receipt would pass the plan's piece limit; finalize decides).
        Map<String, Object> warning = receiving.pieceLimitWarning(sessionId);
        if (warning == null) {
            return ResponseEntity.status(HttpStatus.CREATED).body(Map.of("lineId", lineId.toString()));
        }
        return ResponseEntity.status(HttpStatus.CREATED)
            .body(Map.of("lineId", lineId.toString(), "pieceLimitWarning", warning));
    }

    @PutMapping("/sessions/{sessionId}/lines/{lineId}")
    @PreAuthorize("hasAnyRole('OWNER','MANAGER')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void updateLine(@PathVariable UUID sessionId,
                           @PathVariable UUID lineId,
                           @RequestBody UpdateLineRequest req) {
        receiving.updateLine(sessionId, lineId, req.quantity());
    }

    @DeleteMapping("/sessions/{sessionId}/lines/{lineId}")
    @PreAuthorize("hasAnyRole('OWNER','MANAGER')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteLine(@PathVariable UUID sessionId, @PathVariable UUID lineId) {
        receiving.deleteLine(sessionId, lineId);
    }

    // ── Delete ────────────────────────────────────────────────────────────────

    @DeleteMapping("/sessions/{sessionId}")
    @PreAuthorize("hasAnyRole('OWNER','MANAGER')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteSession(@PathVariable UUID sessionId) {
        receiving.deleteSession(sessionId);
    }

    // ── Finalize ──────────────────────────────────────────────────────────────

    @PostMapping("/sessions/{sessionId}/finalize")
    @PreAuthorize("hasAnyRole('OWNER','MANAGER')")
    public Map<String, Object> finalize(
            @PathVariable UUID sessionId,
            @AuthenticationPrincipal CustomUserDetails principal) {
        int count = receiving.finalize(sessionId, principal.userId());
        return Map.of("piecesCreated", count);
    }

    // ── Labels ────────────────────────────────────────────────────────────────

    @GetMapping("/sessions/{sessionId}/labels")
    @PreAuthorize("hasAnyRole('OWNER','MANAGER')")
    public ResponseEntity<byte[]> getLabels(
            @PathVariable UUID sessionId,
            @RequestParam(required = false) Float widthMm,
            @RequestParam(required = false) Float heightMm) throws IOException {
        byte[] pdf = labels.generateSessionLabels(sessionId, widthMm, heightMm);
        return pdfResponse(pdf, "labels-" + sessionId + ".pdf");
    }

    @PostMapping("/sessions/{sessionId}/reprint")
    @PreAuthorize("hasAnyRole('OWNER','MANAGER')")
    public ResponseEntity<byte[]> reprint(
            @PathVariable UUID sessionId,
            @RequestBody(required = false) ReprintRequest req,
            @AuthenticationPrincipal CustomUserDetails principal) throws IOException {
        String note = req != null ? req.note() : null;
        Float wMm   = req != null ? req.widthMm()  : null;
        Float hMm   = req != null ? req.heightMm() : null;
        byte[] pdf  = labels.reprint(sessionId, principal.userId(), note, wMm, hMm);
        return pdfResponse(pdf, "reprint-" + sessionId + ".pdf");
    }

    // ── Per-variant labels ────────────────────────────────────────────────────

    @GetMapping("/sessions/{sessionId}/variants/{variantId}/labels")
    @PreAuthorize("hasAnyRole('OWNER','MANAGER')")
    public ResponseEntity<byte[]> getVariantLabels(
            @PathVariable UUID sessionId,
            @PathVariable UUID variantId,
            @RequestParam(required = false) Float widthMm,
            @RequestParam(required = false) Float heightMm) throws IOException {
        LabelService.VariantPdf result = labels.generateVariantLabels(sessionId, variantId, widthMm, heightMm);
        String rawSku = result.sku() != null ? result.sku() : "";
        String safeSku = rawSku.replaceAll("[^a-zA-Z0-9._-]", "_");
        String filename = safeSku.isEmpty()
            ? "labels-" + variantId.toString().substring(0, 8) + ".pdf"
            : "labels-" + safeSku + ".pdf";
        return pdfResponse(result.pdf(), filename);
    }

    @PostMapping("/sessions/{sessionId}/variants/{variantId}/reprint")
    @PreAuthorize("hasAnyRole('OWNER','MANAGER')")
    public ResponseEntity<byte[]> reprintVariant(
            @PathVariable UUID sessionId,
            @PathVariable UUID variantId,
            @RequestBody(required = false) ReprintRequest req,
            @AuthenticationPrincipal CustomUserDetails principal) throws IOException {
        String note = req != null ? req.note() : null;
        Float wMm   = req != null ? req.widthMm()  : null;
        Float hMm   = req != null ? req.heightMm() : null;
        byte[] pdf  = labels.reprintVariant(sessionId, variantId, principal.userId(), note, wMm, hMm);
        return pdfResponse(pdf, "reprint-" + variantId + ".pdf");
    }

    // ── Pieces (barcodes) ─────────────────────────────────────────────────────

    @GetMapping("/sessions/{sessionId}/pieces")
    @PreAuthorize("hasAnyRole('OWNER','MANAGER')")
    public List<Map<String, Object>> getSessionPieces(@PathVariable UUID sessionId) {
        return receiving.getSessionPieces(sessionId);
    }

    // ── Variant search ────────────────────────────────────────────────────────

    @GetMapping("/variants/search")
    @PreAuthorize("hasAnyRole('OWNER','MANAGER')")
    public List<Map<String, Object>> searchVariants(@RequestParam String q) {
        return receiving.searchVariants(q);
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    // No produces= on the label mappings (like PieceLabelController): it would also bind the JSON
    // error bodies (e.g. 409 COUNT_ONLY_NO_LABELS) to application/pdf and turn them into a 500.
    // The content type is set on the success response here.
    private ResponseEntity<byte[]> pdfResponse(byte[] pdf, String filename) {
        return ResponseEntity.ok()
            .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=\"" + filename + "\"")
            .contentType(MediaType.APPLICATION_PDF)
            .body(pdf);
    }

    // ── Request records ───────────────────────────────────────────────────────

    /**
     * mode: "print_stick" (default when absent) | "count_only" | "factory" (flexible labeling only).
     * labelRunId: factory only — the open factory run the session receives.
     */
    public record CreateSessionRequest(
        String locationId, String reference, String supplierName, String note, String mode, String labelRunId) {}

    /** returnSource (S1b, optional): the Return To Receive alert this line brings back — see ReceivingService. */
    public record AddLineRequest(String variantId, int quantity, String returnSource) {}

    public record UpdateLineRequest(int quantity) {}

    public record ReprintRequest(String note, Float widthMm, Float heightMm) {}
}
