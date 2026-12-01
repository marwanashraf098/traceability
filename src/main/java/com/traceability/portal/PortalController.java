package com.traceability.portal;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Public returns portal — unauthenticated (SecurityConfig permitAll /api/v1/portal/**),
 * rate-limited at nginx (zone "portal": 30 requests/minute per client IP, burst 15 — deploy/nginx.conf)
 * and, for lookup, in the app: per order key (5 failures / 60 min) and per client IP (P1: 20 failures
 * / 60 min across order keys, the IP stored only as an HMAC).
 *
 * Unknown or disabled slug → 404 with no body. A lookup failure of ANY kind → 404 with the
 * one generic message below, so a caller can never tell which check failed. Nothing about
 * the order number, phone or outcome is logged here.
 */
@RestController
@RequestMapping("/api/v1/portal")
public class PortalController {

    static final String NOT_FOUND_MESSAGE = "We couldn't find a returnable order with those details.";
    static final String THROTTLED_MESSAGE = "Too many attempts. Please try again later.";
    // P4c — the portal (P4d) renders its own EN / AR copy from "code"; these are the API's plain fallbacks.
    static final String TOO_OLD_MESSAGE = "Orders placed before this date can't be looked up online.";
    static final String UNAVAILABLE_MESSAGE = "We can't look up this order online right now.";
    static final String BUSY_MESSAGE = "We're busy checking orders right now. Please try again in a minute.";

    private final PortalService portal;
    private final ObjectMapper  mapper;
    private final PortalPhotoService photos;

    public PortalController(PortalService portal, ObjectMapper mapper, PortalPhotoService photos) {
        this.portal = portal;
        this.mapper = mapper;
        this.photos = photos;
    }

    static final String PHOTO_INVALID_MESSAGE = "This photo couldn't be used.";

    /**
     * P3 — upload one photo of an item being returned (multipart field "file"). Auth = the lookup
     * token as a Bearer header; the photo belongs to that token's order. 201 {photoId, width,
     * height}; 400 {error: PHOTO_REQUIRED | PHOTO_TOO_LARGE | PHOTO_TYPE | PHOTO_PIXELS |
     * PHOTO_UNREADABLE}; 401 / 429 with the generic messages. The file is never logged.
     */
    @PostMapping("/{slug}/photos")
    public ResponseEntity<Map<String, Object>> uploadPhoto(
            @PathVariable String slug,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestParam(value = "file", required = false) org.springframework.web.multipart.MultipartFile file) {
        String token = authorization != null && authorization.startsWith("Bearer ")
            ? authorization.substring("Bearer ".length()).trim() : null;
        byte[] bytes;
        try {
            bytes = file == null || file.isEmpty() ? null
                : file.getSize() > PortalPhotoService.MAX_BYTES ? new byte[PortalPhotoService.MAX_BYTES + 1]
                : file.getBytes();
        } catch (java.io.IOException e) {
            bytes = new byte[0];
        }
        return photos.upload(slug, token, bytes)
            .map(r -> switch (r.outcome()) {
                case CREATED -> {
                    Map<String, Object> body = new java.util.LinkedHashMap<>();
                    body.put("photoId", r.photoId().toString());
                    body.put("width", r.width());
                    body.put("height", r.height());
                    yield ResponseEntity.status(HttpStatus.CREATED).body(body);
                }
                case UNAUTHORIZED -> ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                                        .body(Map.<String, Object>of("message", UNAUTHORIZED_MESSAGE));
                case THROTTLED -> ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                                        .body(Map.<String, Object>of("message", THROTTLED_MESSAGE));
                case INVALID -> ResponseEntity.status(HttpStatus.BAD_REQUEST)
                                        .body(Map.<String, Object>of("error", r.code(), "message", PHOTO_INVALID_MESSAGE));
            })
            .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @GetMapping("/{slug}/config")
    public ResponseEntity<Map<String, Object>> config(@PathVariable String slug) {
        return portal.config(slug)
            .map(ResponseEntity::ok)
            .orElseGet(() -> ResponseEntity.notFound().build());
    }

    static final String UNAUTHORIZED_MESSAGE = "Your session has expired. Please look up your order again.";
    static final String INVALID_MESSAGE      = "We couldn't accept this return request. Please start again.";
    static final String CONFLICT_MESSAGE     = "Some items are no longer available. Please start again.";

    /**
     * Step 4b — customer submits a return request. Auth = the lookup token as a Bearer header
     * (no cookies). 401 / 400 / 409 each carry one generic message; the response on success is
     * { reference, status } only — no PII.
     */
    @PostMapping("/{slug}/requests")
    public ResponseEntity<Map<String, Object>> submit(@PathVariable String slug,
                                                      @RequestHeader(value = "Authorization", required = false) String authorization,
                                                      @RequestBody(required = false) String rawBody) {
        String token = authorization != null && authorization.startsWith("Bearer ")
            ? authorization.substring("Bearer ".length()).trim() : null;
        // Parsed here, not by Spring: a malformed body must get the same generic 400, and the
        // global catch-all handler would otherwise turn a deserialization error into a 500.
        PortalService.SubmitRequest req = parseSubmitBody(rawBody);
        return portal.submit(slug, token, req)
            .map(r -> switch (r.outcome()) {
                case CREATED      -> ResponseEntity.status(HttpStatus.CREATED).body(r.body());
                case UNAUTHORIZED -> ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                                         .body(Map.<String, Object>of("message", UNAUTHORIZED_MESSAGE));
                case INVALID      -> ResponseEntity.status(HttpStatus.BAD_REQUEST).body(invalid(r.body()));
                case CONFLICT     -> ResponseEntity.status(HttpStatus.CONFLICT)
                                         .body(Map.<String, Object>of("message", CONFLICT_MESSAGE));
            })
            .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /**
     * Merge exchange requests S2 (2026-12-01) — another item for the customer's open exchange (same line shape as
     * submit). 200 {reference, status, itemsCount}; 409 {code: REQUEST_ALREADY_DECIDED} once the merchant decided /
     * booked it (the portal then offers a new request); 409 conflict when a piece was just taken; 400 / 401 generic.
     */
    @PostMapping("/{slug}/requests/{reference}/items")
    public ResponseEntity<Map<String, Object>> addItems(@PathVariable String slug, @PathVariable String reference,
                                                        @RequestHeader(value = "Authorization", required = false) String authorization,
                                                        @RequestBody(required = false) String rawBody) {
        String token = authorization != null && authorization.startsWith("Bearer ")
            ? authorization.substring("Bearer ".length()).trim() : null;
        PortalService.SubmitRequest req = parseSubmitBody(rawBody);
        return portal.addItems(slug, token, reference, req)
            .map(r -> switch (r.outcome()) {
                case OK              -> ResponseEntity.ok(r.body());
                case UNAUTHORIZED    -> ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                                            .body(Map.<String, Object>of("message", UNAUTHORIZED_MESSAGE));
                case INVALID         -> ResponseEntity.status(HttpStatus.BAD_REQUEST).body(invalid(r.body()));
                case ALREADY_DECIDED -> ResponseEntity.status(HttpStatus.CONFLICT).body(r.body());
                case CONFLICT        -> ResponseEntity.status(HttpStatus.CONFLICT)
                                            .body(Map.<String, Object>of("message", CONFLICT_MESSAGE));
            })
            .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /**
     * Returns portal fees F2 — the fee and what is due for the customer's current choices (same body as submit;
     * nothing is written). 200 {applies:false} or {applies:true, fee, refundDue | collect, …}; 401 / 400 with the
     * generic messages; 404 when fees are off. Auth = the lookup token as a Bearer header.
     */
    @PostMapping("/{slug}/quote")
    public ResponseEntity<Map<String, Object>> quote(@PathVariable String slug,
                                                     @RequestHeader(value = "Authorization", required = false) String authorization,
                                                     @RequestBody(required = false) String rawBody) {
        String token = authorization != null && authorization.startsWith("Bearer ")
            ? authorization.substring("Bearer ".length()).trim() : null;
        PortalService.SubmitRequest req = parseSubmitBody(rawBody);
        return portal.quote(slug, token, req)
            .map(r -> switch (r.outcome()) {
                case OK           -> ResponseEntity.ok(r.body());
                case UNAUTHORIZED -> ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                                        .body(Map.<String, Object>of("message", UNAUTHORIZED_MESSAGE));
                case INVALID      -> ResponseEntity.status(HttpStatus.BAD_REQUEST).body(invalid(r.body()));
            })
            .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /**
     * Returns portal fees F3 — the products a line can be exchanged for when the store allows a different product
     * (variantId or orderItemId of the line; optional q searches titles). 200 {paidPrice, products} or
     * {blocked: approximate_price}; 401 / 400 with the generic messages; 404 when fees or the setting are off.
     */
    @GetMapping("/{slug}/catalogue")
    public ResponseEntity<Map<String, Object>> catalogue(@PathVariable String slug,
                                                         @RequestHeader(value = "Authorization", required = false) String authorization,
                                                         @RequestParam(value = "variantId", required = false) String variantId,
                                                         @RequestParam(value = "orderItemId", required = false) String orderItemId,
                                                         @RequestParam(value = "q", required = false) String q) {
        String token = authorization != null && authorization.startsWith("Bearer ")
            ? authorization.substring("Bearer ".length()).trim() : null;
        UUID variant, item;
        try {
            variant = variantId == null ? null : UUID.fromString(variantId);
            item = orderItemId == null ? null : UUID.fromString(orderItemId);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.<String, Object>of("message", INVALID_MESSAGE));
        }
        return portal.catalogue(slug, token, variant, item, q)
            .map(r -> switch (r.outcome()) {
                case OK           -> ResponseEntity.ok(r.body());
                case UNAUTHORIZED -> ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                                        .body(Map.<String, Object>of("message", UNAUTHORIZED_MESSAGE));
                case INVALID      -> ResponseEntity.status(HttpStatus.BAD_REQUEST).body(invalid(r.body()));
            })
            .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /** Null when unparseable — PortalService then answers INVALID (after the token check). */
    private PortalService.SubmitRequest parseSubmitBody(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            JsonNode n = mapper.readTree(raw);
            List<PortalService.SubmitLine> lines = new ArrayList<>();
            for (JsonNode l : n.path("lines")) {
                // Step 6a: an untracked order line is referenced by orderItemId (variantId optional).
                UUID orderItemId = l.hasNonNull("orderItemId") ? UUID.fromString(l.get("orderItemId").asText()) : null;
                UUID variantId = orderItemId != null && !l.hasNonNull("variantId") ? null
                    : UUID.fromString(l.path("variantId").asText());
                Integer quantity = l.path("quantity").isInt() ? l.path("quantity").asInt() : null;
                // P3: the uploaded photos of this line (claimed by the submission).
                List<UUID> photoIds = new ArrayList<>();
                for (JsonNode pid : l.path("photoIds")) photoIds.add(UUID.fromString(pid.asText()));
                // 2026-12-01 (prod incident, main 174e358b): a multi-item exchange line carries its own replacement —
                // read it here, or every Bosta exchange from the portal arrives without one (generic 400).
                UUID lineReplacement = l.hasNonNull("replacementVariantId")
                    ? UUID.fromString(l.get("replacementVariantId").asText()) : null;
                lines.add(new PortalService.SubmitLine(variantId, quantity, l.path("reasonCode").asText(null), orderItemId,
                    photoIds, lineReplacement));
            }
            String email = n.hasNonNull("email") ? n.get("email").asText() : null;
            String note  = n.hasNonNull("note")  ? n.get("note").asText()  : null;
            String districtId = n.hasNonNull("districtId") ? n.get("districtId").asText() : null;
            // Step 5b: an exchange carries mode, the wanted variant and the refund-fallback choice.
            String mode = n.hasNonNull("mode") ? n.get("mode").asText() : null;
            UUID replacement = n.hasNonNull("replacementVariantId")
                ? UUID.fromString(n.get("replacementVariantId").asText()) : null;
            Boolean fallback = n.hasNonNull("refundFallbackOk") ? n.get("refundFallbackOk").asBoolean() : null;
            // V117: the pickup address — 'order' (default: the delivery address) or 'custom'.
            String addressSource = n.hasNonNull("addressSource") ? n.get("addressSource").asText() : null;
            PortalService.CustomAddress custom = "custom".equals(addressSource)
                ? new PortalService.CustomAddress(text(n, "cityId"), text(n, "districtId"), text(n, "firstLine"),
                    text(n, "secondLine"), text(n, "buildingNumber"), text(n, "floor"), text(n, "apartment"))
                : null;
            // P2: the refund method and its details (validated by PortalService / RefundDetails).
            String refundMethod = n.hasNonNull("refundMethod") ? n.get("refundMethod").asText() : null;
            JsonNode refundDetails = n.hasNonNull("refundDetails") ? n.get("refundDetails") : null;
            return new PortalService.SubmitRequest(lines, email, note, districtId, mode, replacement, fallback,
                addressSource, custom, refundMethod, refundDetails);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * The 400 body: the generic message (unchanged) plus, since 2026-12-01, the reason {@code code} the portal shows in
     * the customer's language (PortalService codes: ITEMS_INVALID, ITEM_NOT_AVAILABLE, REPLACEMENT_MISSING, …).
     */
    static Map<String, Object> invalid(Map<String, Object> body) {
        Object code = body == null ? null : body.get("code");
        return code == null ? Map.<String, Object>of("message", INVALID_MESSAGE)
                            : Map.<String, Object>of("message", INVALID_MESSAGE, "code", code);
    }

    private static String text(JsonNode n, String field) {
        return n.hasNonNull(field) ? n.get(field).asText() : null;
    }

    /**
     * V117 — a city's districts for a different pickup address. Auth = the lookup token as a
     * Bearer header (401 with the generic session message otherwise). mode=exchange keeps only
     * districts Bosta can also deliver to. Reference data only — never a street address.
     */
    @GetMapping("/{slug}/districts")
    public ResponseEntity<Map<String, Object>> districts(@PathVariable String slug,
                                                         @RequestHeader(value = "Authorization", required = false) String authorization,
                                                         @RequestParam(value = "cityId", required = false) String cityId,
                                                         @RequestParam(value = "mode", required = false) String mode) {
        String token = authorization != null && authorization.startsWith("Bearer ")
            ? authorization.substring("Bearer ".length()).trim() : null;
        return portal.districts(slug, token, cityId, "exchange".equals(mode))
            .map(r -> switch (r.outcome()) {
                case OK           -> ResponseEntity.ok(r.body());
                case UNAUTHORIZED -> ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                                         .body(Map.<String, Object>of("message", UNAUTHORIZED_MESSAGE));
            })
            .orElseGet(() -> ResponseEntity.notFound().build());
    }

    public record LookupRequest(String orderNumber, String phone) {}

    @PostMapping("/{slug}/lookup")
    public ResponseEntity<Map<String, Object>> lookup(@PathVariable String slug,
                                                      @RequestBody(required = false) LookupRequest req,
                                                      jakarta.servlet.http.HttpServletRequest http) {
        String orderNumber = req == null ? null : req.orderNumber();
        String phone       = req == null ? null : req.phone();
        // The real client IP: nginx overwrites X-Forwarded-For and Tomcat's RemoteIpValve trusts it
        // only from the internal proxy (server.forward-headers-strategy: native).
        return portal.lookup(slug, orderNumber, phone, http.getRemoteAddr())
            .map(r -> switch (r.outcome()) {
                case SUCCESS   -> ResponseEntity.ok(r.body());
                case THROTTLED -> ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                                      .body(Map.<String, Object>of("message", THROTTLED_MESSAGE));
                case NOT_FOUND -> ResponseEntity.status(HttpStatus.NOT_FOUND)
                                      .body(Map.<String, Object>of("message", NOT_FOUND_MESSAGE));
                // P4c (on-demand lookup, flag-gated): stable codes for the portal to render. TOO_OLD and
                // UNAVAILABLE stay 404 — neither says the typed order exists; BUSY is 503 + Retry-After.
                case TOO_OLD -> ResponseEntity.status(HttpStatus.NOT_FOUND)
                                      .body(Map.<String, Object>of("code", "TOO_OLD", "date", r.body().get("date"),
                                          "message", TOO_OLD_MESSAGE));
                case UNAVAILABLE -> ResponseEntity.status(HttpStatus.NOT_FOUND)
                                      .body(Map.<String, Object>of("code", "UNAVAILABLE", "message", UNAVAILABLE_MESSAGE));
                case BUSY -> ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                                      .header(org.springframework.http.HttpHeaders.RETRY_AFTER, "60")
                                      .body(Map.<String, Object>of("code", "BUSY", "message", BUSY_MESSAGE));
            })
            .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /** A versioned URL whose ?v= matches the current logo never changes content: cache it for good. */
    static final org.springframework.http.CacheControl LOGO_IMMUTABLE =
        org.springframework.http.CacheControl.maxAge(java.time.Duration.ofDays(365)).cachePublic().immutable();
    /** No ?v=, or a stale one (the logo was replaced): revalidate hourly against the ETag. */
    static final org.springframework.http.CacheControl LOGO_REVALIDATE =
        org.springframework.http.CacheControl.maxAge(java.time.Duration.ofHours(1)).cachePublic();

    /**
     * P1 — the merchant's uploaded logo, served by this app so the portal stays under CSP
     * img-src 'self'. ETag = the bytes' SHA-256; a matching If-None-Match gets 304 without the
     * bytes being read. /config's logoUrl carries ?v= (the first 12 hex digits of that SHA-256):
     * when it matches the current logo the answer is cacheable for a year (immutable); a missing
     * or stale ?v= gets the current bytes with the 1-hour + ETag policy. 404 (no body) for an
     * unknown or disabled slug or no uploaded logo.
     */
    @GetMapping("/{slug}/logo")
    public ResponseEntity<byte[]> logo(@PathVariable String slug,
                                       @RequestParam(value = "v", required = false) String version,
                                       @RequestHeader(value = "If-None-Match", required = false) String ifNoneMatch) {
        return portal.logo(slug, ifNoneMatch, version)
            .map(l -> {
                ResponseEntity.BodyBuilder b = ResponseEntity.status(l.bytes() == null ? HttpStatus.NOT_MODIFIED : HttpStatus.OK)
                    .eTag(l.etag())
                    .cacheControl(l.current() ? LOGO_IMMUTABLE : LOGO_REVALIDATE)
                    .header("X-Content-Type-Options", "nosniff");
                return l.bytes() == null ? b.<byte[]>build()
                    : b.contentType(org.springframework.http.MediaType.parseMediaType(l.contentType())).body(l.bytes());
            })
            .orElseGet(() -> ResponseEntity.notFound().build());
    }
}
