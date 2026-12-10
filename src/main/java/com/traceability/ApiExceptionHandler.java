package com.traceability;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.traceability.integrations.shopify.ShopifyOAuthException;
import com.traceability.integrations.shopify.ShopifySessionTokenExchangeException;
import com.traceability.integrations.shopify.ShopifyStoreDisconnectedException;
import com.traceability.integrations.shopify.ShopifyStoreNeedsReauthException;
import com.traceability.integrations.shopify.ShopifyTransientException;
import com.traceability.inventory.AwbMismatchException;
import com.traceability.inventory.LookupNotFoundException;
import com.traceability.inventory.PieceCommittedException;
import com.traceability.inventory.PieceOutOnTransferException;
import com.traceability.inventory.ReturnSessionException;
import com.traceability.integrations.bosta.NoBostaAccountException;
import com.traceability.inventory.StateConflictException;
import com.traceability.inventory.TransferException;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.MissingRequestCookieException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.beans.TypeMismatchException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Handles exceptions before any resolver can call response.sendError(), which triggers
 * a Servlet error dispatch to /error. On that dispatch, JwtAuthenticationFilter
 * (OncePerRequestFilter) does not re-run, leaving an empty security context. Spring
 * Security's anyRequest().authenticated() then overrides the original status with 401.
 *
 * Returning ResponseEntity directly bypasses sendError() entirely — no error dispatch,
 * no /error path, no status override.
 */
@RestControllerAdvice
public class ApiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    record OAuthErrorBody(
            String code,
            @JsonProperty("message_en") String messageEn,
            @JsonProperty("message_ar") String messageAr) {}

    record CommittedErrorBody(String error, String orderId, String orderNumber) {}

    // S0 (2026-11-29): `message` is a fixed text — never the exception's message, which can carry a provider
    // response body (e.g. Shopify's client-credentials rejection). The detail is logged with the correlation id
    // (X-Request-Id, CorrelationIdFilter), which the body also carries so support can find the log line.
    record ReauthErrorBody(String error, String message, String shop, String correlationId) {}

    static final String REAUTH_MESSAGE = "Shopify needs this store to be reconnected.";
    static final String DISCONNECTED_MESSAGE = "This Shopify store is disconnected.";

    private static String correlationId() {
        return org.slf4j.MDC.get(com.traceability.web.CorrelationIdFilter.MDC_KEY);
    }

    record AwbMismatchBody(
            String code,
            @JsonProperty("scannedAwb")  String scannedAwb,
            @JsonProperty("existingAwb") String existingAwb,
            @JsonProperty("message_en")  String messageEn,
            @JsonProperty("message_ar")  String messageAr) {}

    @ExceptionHandler(AwbMismatchException.class)
    ResponseEntity<AwbMismatchBody> handleAwbMismatch(AwbMismatchException ex) {
        String en = "Scanned AWB " + ex.getScannedAwb()
                  + " does not match this order's AWB " + ex.getExistingAwb() + ".";
        String ar = "رقم الشحن الممسوح " + ex.getScannedAwb()
                  + " لا يطابق رقم شحن الطلب " + ex.getExistingAwb() + ".";
        return ResponseEntity.status(HttpStatus.CONFLICT)
            .body(new AwbMismatchBody("AWB_MISMATCH", ex.getScannedAwb(), ex.getExistingAwb(), en, ar));
    }

    @ExceptionHandler(PieceCommittedException.class)
    ResponseEntity<CommittedErrorBody> handlePieceCommitted(PieceCommittedException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
            .body(new CommittedErrorBody(
                "PIECE_COMMITTED",
                ex.getOrderId() != null ? ex.getOrderId().toString() : null,
                ex.getOrderNumber()));
    }

    record OutOnTransferErrorBody(
            String code,
            String transferId,
            @JsonProperty("message_en") String messageEn,
            @JsonProperty("message_ar") String messageAr) {}

    // Distinct from PieceCommittedException — there's no order here, only the transfer that
    // owns the piece. Points the operator at reconciling/closing that transfer instead of
    // adjusting the piece directly (see PieceOutOnTransferException javadoc for why).
    @ExceptionHandler(PieceOutOnTransferException.class)
    ResponseEntity<OutOnTransferErrorBody> handlePieceOutOnTransfer(PieceOutOnTransferException ex) {
        String transferId = ex.getTransferId() != null ? ex.getTransferId().toString() : null;
        return ResponseEntity.status(HttpStatus.CONFLICT)
            .body(new OutOnTransferErrorBody(
                "PIECE_OUT_ON_TRANSFER",
                transferId,
                "Piece is out on transfer — reconcile or close the transfer instead of adjusting the piece directly.",
                "القطعة خارج المخزون ضمن عملية نقل — يجب مطابقة أو إغلاق عملية النقل بدلاً من تعديل القطعة مباشرة."));
    }

    record StateConflictBody(
            String code,
            String pieceId,
            String expected,
            String actual) {}

    // FR-22.3: InventoryLedger.transition() throws this when a piece's actual status no
    // longer matches the caller's expected status. Every OTHER existing call site catches
    // this locally and converts it to a domain-specific rejected result (e.g.
    // FulfillService.scan() -> ALREADY_RESERVED) before it ever reaches a controller.
    // TransferService.scanOut() is the first caller that deliberately leaves it uncaught
    // for the winner-path call (the claim already uniquely serialized concurrent scanOut
    // attempts on the same piece before transition() runs, so this specific exception is
    // reserved for a genuinely different, unrelated concurrent mutation) — this handler is
    // the generic fallback for exactly that case, and for any future caller that doesn't
    // add its own local catch. Runs AFTER the @Transactional proxy has already rolled the
    // transaction back (RestControllerAdvice sits outside the AOP transactional boundary),
    // so no partial write survives regardless of which caller reaches this.
    @ExceptionHandler(StateConflictException.class)
    ResponseEntity<StateConflictBody> handleStateConflict(StateConflictException ex) {
        log.warn("Piece state conflict: {}", ex.getMessage());
        return ResponseEntity.status(HttpStatus.CONFLICT)
            .body(new StateConflictBody(
                "STATE_CONFLICT",
                ex.getPieceId(),
                ex.getExpected() != null ? ex.getExpected().db : null,
                ex.getActual()   != null ? ex.getActual().db   : null));
    }

    record TransferErrorBody(
            String code,
            @JsonProperty("message_en") String messageEn,
            @JsonProperty("message_ar") String messageAr) {}

    // FR-22.6: the "command" family of transfer errors (create/reconcile/close — not the
    // scan family, which returns ScanOutResult/ScanBackResult rejected() values instead,
    // mirroring FulfillService.scan()/Invariant 7). Same {code, message_en, message_ar}
    // shape as ShopifyOAuthException — one handler for every TransferException.Code.
    @ExceptionHandler(TransferException.class)
    ResponseEntity<TransferErrorBody> handleTransferException(TransferException ex) {
        return ResponseEntity.status(ex.httpStatus())
            .body(new TransferErrorBody(ex.code().name(), ex.messageEn(), ex.messageAr()));
    }

    // Bazar POS: same {code, message_en, message_ar} shape as TransferException; B2 adds an optional
    // {details} (e.g. BAZAR_ALREADY_SOLD's sale), absent when the exception carries none.
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    record BazarErrorBody(
            String code,
            @JsonProperty("message_en") String messageEn,
            @JsonProperty("message_ar") String messageAr,
            Map<String, Object> details) {}

    @ExceptionHandler(com.traceability.bazar.BazarException.class)
    ResponseEntity<BazarErrorBody> handleBazarException(com.traceability.bazar.BazarException ex) {
        return ResponseEntity.status(ex.httpStatus())
            .body(new BazarErrorBody(ex.code().name(), ex.messageEn(), ex.messageAr(), ex.details()));
    }

    // Kashier S6b — plan limits: {code, message_en, message_ar, details?} (details = {dimension, limit, counted,
    // adding, remaining} on the limit codes; on PLAN_FEATURE_LOCKED: {feature, plans}).
    @ExceptionHandler(com.traceability.billing.entitlements.EntitlementException.class)
    ResponseEntity<BazarErrorBody> handleEntitlementException(
            com.traceability.billing.entitlements.EntitlementException ex) {
        return ResponseEntity.status(ex.httpStatus())
            .body(new BazarErrorBody(ex.code().name(), ex.messageEn(), ex.messageAr(), ex.details()));
    }

    record ReturnSessionErrorBody(
            String code,
            @JsonProperty("message_en") String messageEn,
            @JsonProperty("message_ar") String messageAr,
            Map<String, Object> details) {}

    // FR-24: the only two returns-session failures needing a structured body — "already open"
    // (frontend needs the existing session id to render the Resume-session state) and
    // "close blocked" (frontend needs the exact blocking items, not just a message).
    @ExceptionHandler(ReturnSessionException.class)
    ResponseEntity<ReturnSessionErrorBody> handleReturnSessionException(ReturnSessionException ex) {
        return ResponseEntity.status(ex.httpStatus())
            .body(new ReturnSessionErrorBody(ex.code().name(), ex.messageEn(), ex.messageAr(), ex.details()));
    }

    // Unpack-order S3 — the same {code, message_en, message_ar, details} shape (details: the open pickup session).
    @ExceptionHandler(com.traceability.inventory.UnpackOrderException.class)
    ResponseEntity<ReturnSessionErrorBody> handleUnpackOrderException(com.traceability.inventory.UnpackOrderException ex) {
        return ResponseEntity.status(ex.httpStatus())
            .body(new ReturnSessionErrorBody(ex.code().name(), ex.messageEn(), ex.messageAr(), ex.details()));
    }

    // ClickUp 123ru7v2cc2 — hand-over refused, the order needs a repack: {code, message_en, message_ar, details}.
    @ExceptionHandler(com.traceability.inventory.RepackNeededException.class)
    ResponseEntity<LabelCodeErrorBody> handleRepackNeeded(com.traceability.inventory.RepackNeededException ex) {
        return ResponseEntity.status(ex.httpStatus())
            .body(new LabelCodeErrorBody(com.traceability.inventory.RepackNeededException.CODE, ex.messageEn(),
                ex.messageAr(), ex.details()));
    }

    record LabelCodeErrorBody(
            String code,
            @JsonProperty("message_en") String messageEn,
            @JsonProperty("message_ar") String messageAr,
            List<Map<String, Object>> details) {}

    // Flexible labeling slice 1 — blank label codes (VOID_REFUSED lists each refused code + status).
    @ExceptionHandler(com.traceability.labels.LabelCodeException.class)
    ResponseEntity<LabelCodeErrorBody> handleLabelCodeException(com.traceability.labels.LabelCodeException ex) {
        return ResponseEntity.status(ex.status())
            .body(new LabelCodeErrorBody(ex.code().name(), ex.messageEn(), ex.messageAr(), ex.details()));
    }

    // Warehouse places S1 — same {code, message_en, message_ar, details} shape.
    @ExceptionHandler(com.traceability.places.PlaceException.class)
    ResponseEntity<LabelCodeErrorBody> handlePlaceException(com.traceability.places.PlaceException ex) {
        return ResponseEntity.status(ex.status())
            .body(new LabelCodeErrorBody(ex.code().name(), ex.messageEn(), ex.messageAr(), ex.details()));
    }

    // Warehouse places S2 — a refused place change (InventoryLedger.recordPlaceChange), same shape.
    @ExceptionHandler(com.traceability.inventory.PlaceChangeException.class)
    ResponseEntity<LabelCodeErrorBody> handlePlaceChangeException(com.traceability.inventory.PlaceChangeException ex) {
        return ResponseEntity.status(ex.status())
            .body(new LabelCodeErrorBody(ex.code().name(), ex.messageEn(), ex.messageAr(), List.of()));
    }

    record NoBostaAccountErrorBody(
            String code,
            @JsonProperty("message_en") String messageEn,
            @JsonProperty("message_ar") String messageAr) {}

    @ExceptionHandler(NoBostaAccountException.class)
    ResponseEntity<NoBostaAccountErrorBody> handleNoBostaAccount(NoBostaAccountException ex) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
            .body(new NoBostaAccountErrorBody(ex.code(), ex.messageEn(), ex.messageAr()));
    }

    // Repointed to the base type (FR-DEMO Day 2) so both ShopifyOAuthException and the new
    // DemoException flow through unchanged — same body shape, same status resolution.
    @ExceptionHandler(ApiException.class)
    ResponseEntity<OAuthErrorBody> handleShopifyOAuth(ApiException ex) {
        return ResponseEntity.status(ex.httpStatus())
            .body(new OAuthErrorBody(ex.errorCode(), ex.messageEn(), ex.messageAr()));
    }

    // Shopify token is stale or lacks required scopes. Returning 403 with JSON so the UI can
    // display a reconnect prompt instead of a generic error screen. The detail (which scope was
    // missing, why Shopify rejected the token) is in the log line only — see ReauthErrorBody.
    @ExceptionHandler(ShopifyStoreNeedsReauthException.class)
    ResponseEntity<ReauthErrorBody> handleShopifyNeedsReauth(ShopifyStoreNeedsReauthException ex) {
        log.warn("Shopify store needs reauth: {}", ex.getMessage());
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
            .body(new ReauthErrorBody(
                "SHOPIFY_NEEDS_REAUTH",
                REAUTH_MESSAGE,
                ex.getShopDomain(),
                correlationId()));
    }

    // Mirrors ShopifyStoreNeedsReauthException above — thrown by ShopifyTokenProvider.getValidToken()
    // when the store's status is 'disconnected'. 409: the store exists and is known, but the
    // requested action (token use) conflicts with its current (disconnected) state.
    @ExceptionHandler(ShopifyStoreDisconnectedException.class)
    ResponseEntity<ReauthErrorBody> handleShopifyDisconnected(ShopifyStoreDisconnectedException ex) {
        log.warn("Shopify store disconnected: {}", ex.getMessage());
        return ResponseEntity.status(HttpStatus.CONFLICT)
            .body(new ReauthErrorBody(
                "SHOPIFY_STORE_DISCONNECTED",
                DISCONNECTED_MESSAGE,
                ex.getShopDomain(),
                correlationId()));
    }

    // Shopify session-token exchange returned 4xx — the session token was rejected by Shopify.
    // This does NOT mean the refresh token is invalid; do NOT mark the store needs_reauth.
    @ExceptionHandler(ShopifySessionTokenExchangeException.class)
    ResponseEntity<Void> handleSessionTokenExchange(ShopifySessionTokenExchangeException ex) {
        log.warn("Session token exchange failed: {}", ex.getMessage());
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY).build();
    }

    // Shopify 5xx or timeout on any token operation — transient, no state change.
    @ExceptionHandler(ShopifyTransientException.class)
    ResponseEntity<Void> handleShopifyTransient(ShopifyTransientException ex) {
        log.warn("Shopify transient failure: {}", ex.getMessage());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
    }

    // Missing traced_refresh cookie on POST /api/v1/auth/refresh → 401 (not 400/500).
    // refresh() uses required=false so this is a safety net for any future @CookieValue endpoint.
    @ExceptionHandler(MissingRequestCookieException.class)
    ResponseEntity<Void> handleMissingCookie(MissingRequestCookieException ex) {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
    }

    // Missing required @RequestHeader → 401 instead of 400; same contract as missing cookie.
    @ExceptionHandler(MissingRequestHeaderException.class)
    ResponseEntity<Void> handleMissingHeader(MissingRequestHeaderException ex) {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
    }

    record LookupNotFoundBody(String code, String query) {}

    // Distinguishes genuine lookup misses (PIECE_NOT_FOUND, TRACKING_NOT_FOUND) from
    // DATABASE_ERROR 500s so worker apps can tell the user to re-scan vs. call support.
    @ExceptionHandler(LookupNotFoundException.class)
    ResponseEntity<LookupNotFoundBody> handleLookupNotFound(LookupNotFoundException ex) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
            .body(new LookupNotFoundBody(ex.getCode(), ex.getQuery()));
    }

    record UnreadableBodyBody(String error, String message) {}

    // A missing or unreadable request body (malformed JSON, wrong type) is the caller's mistake →
    // 400, not the catch-all 500. Never log or echo the body or the parser's message: it can carry
    // what the caller sent (an ops request body carries a password).
    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<UnreadableBodyBody> handleUnreadableBody(HttpMessageNotReadableException ex) {
        return ResponseEntity.badRequest()
            .body(new UnreadableBodyBody("BAD_REQUEST_BODY", "The request body is missing or not readable"));
    }

    record BadParamBody(String error, String message) {}

    // A query / path parameter of the wrong type (?limit=abc, a non-UUID id) or a missing required
    // one is the caller's mistake → 400 with the standard {error, message} body, not the catch-all
    // 500. The message names the parameter only — never the value the caller sent.
    @ExceptionHandler(TypeMismatchException.class)
    ResponseEntity<BadParamBody> handleTypeMismatch(TypeMismatchException ex) {
        String name = ex.getPropertyName() != null ? ex.getPropertyName() : "parameter";
        return ResponseEntity.badRequest().body(new BadParamBody("BAD_REQUEST_PARAM", "Parameter '" + name + "' has the wrong type"));
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    ResponseEntity<BadParamBody> handleMissingParam(MissingServletRequestParameterException ex) {
        return ResponseEntity.badRequest().body(new BadParamBody("BAD_REQUEST_PARAM", "Parameter '" + ex.getParameterName() + "' is required"));
    }

    record UploadErrorBody(String error, String message) {}

    // An upload over spring.servlet.multipart (8 MB file / 10 MB request) is refused while the
    // request is parsed, before any controller runs — 413 with a clear code, not the catch-all 500.
    // Each endpoint enforces its own smaller cap (the portal logo: 2 MB → LOGO_TOO_LARGE).
    @ExceptionHandler(org.springframework.web.multipart.MaxUploadSizeExceededException.class)
    ResponseEntity<UploadErrorBody> handleUploadTooLarge(org.springframework.web.multipart.MaxUploadSizeExceededException ex) {
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
            .body(new UploadErrorBody("FILE_TOO_LARGE", "The file is too large."));
    }

    // A malformed multipart body → 400. Never echoes what was sent.
    @ExceptionHandler(org.springframework.web.multipart.MultipartException.class)
    ResponseEntity<UploadErrorBody> handleBadMultipart(org.springframework.web.multipart.MultipartException ex) {
        return ResponseEntity.badRequest()
            .body(new UploadErrorBody("BAD_UPLOAD", "The upload couldn't be read."));
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Void> handleResponseStatus(ResponseStatusException ex) {
        return ResponseEntity.status(ex.getStatusCode()).build();
    }

    record ConstraintBody(String error, String message) {}

    // DataIntegrityViolationException from a DB CHECK or UNIQUE constraint that fires before the
    // Shopify try-catch in a controller (e.g. INSERT with a short name, or ON CONFLICT path).
    // Without this handler the exception reaches handleGeneral and returns a bodyless 500.
    @ExceptionHandler(DataIntegrityViolationException.class)
    ResponseEntity<ConstraintBody> handleConstraintViolation(DataIntegrityViolationException ex) {
        String detail = ex.getMostSpecificCause().getMessage();
        log.warn("Data integrity violation: {}", detail);
        return ResponseEntity.badRequest()
            .body(new ConstraintBody("CONSTRAINT_VIOLATION", mapConstraintMessage(detail)));
    }

    private static String mapConstraintMessage(String detail) {
        if (detail == null) return "A data constraint was violated";
        if (detail.contains("locations_name_length"))
            return "Location name must be at least 3 characters";
        if (detail.contains("stores_cc_requires_credentials"))
            return "Store credentials are incomplete — reconnect the store via the custom-app card";
        return "A data constraint was violated";
    }

    // B10: the caller's authorities are logged (below), never sent to the browser.
    record AccessDeniedBody(String error, String path) {}

    // Must be caught explicitly: @PreAuthorize throws AccessDeniedException through Spring MVC,
    // which DispatcherServlet would otherwise pass to ExceptionHandlerExceptionResolver before
    // ExceptionTranslationFilter can invoke the AccessDeniedHandler.
    // Logs user + granted authorities + method + URI so role-name mismatches are immediately
    // visible without enabling Spring Security DEBUG. Returns a JSON body so the frontend can
    // distinguish a 403 from a network error and display a useful message.
    @ExceptionHandler(AccessDeniedException.class)
    ResponseEntity<AccessDeniedBody> handleAccessDenied(AccessDeniedException ex,
                                                        HttpServletRequest request) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        String user        = auth != null ? auth.getName() : "anonymous";
        String authorities = auth != null
            ? auth.getAuthorities().stream()
                  .map(GrantedAuthority::getAuthority)
                  .collect(Collectors.joining(","))
            : "none";
        log.warn("Access denied: user={} authorities=[{}] {}", user, authorities,
                 request.getMethod() + " " + request.getRequestURI());
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
            .body(new AccessDeniedBody("ACCESS_DENIED", request.getRequestURI()));
    }

    record DbErrorBody(String error, String detail) {}

    // Bad SQL grammar = code bug (wrong types, bad cast, typo in column name). Log at ERROR so
    // it surfaces in alerting; return 500 with a JSON body so the frontend isn't left with a blank.
    @ExceptionHandler(BadSqlGrammarException.class)
    ResponseEntity<DbErrorBody> handleBadSqlGrammar(BadSqlGrammarException ex) {
        log.error("Bad SQL grammar (type/cast bug) — fix the SQL: {}",
                  ex.getMostSpecificCause().getMessage());
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
            .body(new DbErrorBody("DATABASE_ERROR", "SQL type error — contact support"));
    }

    // Generic DataAccessException fallback: catches any remaining Spring DAO exception
    // (connection errors, lock timeouts, etc.) that no more-specific handler claimed.
    // DataIntegrityViolationException and BadSqlGrammarException have their own handlers above.
    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<DbErrorBody> handleDataAccess(DataAccessException ex) {
        // The full stack trace (prod 2026-12-09: the message alone didn't say WHICH query found no row). Spring's DAO
        // messages carry SQL with ? placeholders, never the bound values; this handler never sees an integrity
        // violation (its own handler above), whose Detail line can quote a key value.
        log.error("Unexpected database error: {}", ex.getMostSpecificCause().getMessage(), ex);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
            .body(new DbErrorBody("DATABASE_ERROR", "Unexpected database error — contact support"));
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Void> handleGeneral(Exception ex) {
        log.error("Unhandled exception", ex);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
    }
}
