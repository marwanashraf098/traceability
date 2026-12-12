package com.traceability.integrations.shopify;

import com.traceability.identity.CustomUserDetails;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.util.Map;

/**
 * Shopify OAuth — install stub + callback (Path-1 and Path-2).
 *
 * Path-1: authenticated Owner hits POST /api/v1/shopify/oauth/initiate → receives consent URL →
 *   browser goes to Shopify → Shopify redirects to GET /auth/shopify/callback.
 *
 * Path-2: merchant clicks "Add app" in App Store → Shopify hits GET /auth/shopify/install →
 *   controller creates null-tenant state → redirects to consent.
 *   Callback with null-tenant state uses the resolve-or-create decision tree in
 *   ShopifyOAuthService.linkOrProvision (Day 2).
 *
 * Security:
 *   - initiate: JWT-authenticated (Owner only). tenant_id from JWT, never from query param.
 *   - install / callback: unauthenticated. HMAC + state are the only trust anchors.
 *   - HMAC is verified before ANY DB read or write.
 *   - Timestamp freshness (300 s) checked after HMAC on both install and callback.
 *   - TenantContext is managed inside ShopifyOAuthService — controller does not touch it.
 */
@RestController
public class ShopifyOAuthController {

    private static final String SHOP_DOMAIN_PATTERN = "[a-zA-Z0-9][a-zA-Z0-9-]*\\.myshopify\\.com";
    private static final int    TIMESTAMP_WINDOW_SECONDS = 300;

    private static final Logger log = LoggerFactory.getLogger(ShopifyOAuthController.class);

    /**
     * Browser-facing failure codes for install()/callback(). These are the ONLY values ever
     * placed in the failure redirect — nothing from the request (shop, state, host, message)
     * is reflected, since several failure branches are for unverified requests.
     * The connections page (ShopifyConnectionCard) maps each to an EN/AR message.
     */
    enum BrowserError { SHOP_LINKED_ELSEWHERE, SHOP_MISMATCH, INSTALL_EXPIRED, INSTALL_FAILED }

    private final ShopifyOAuthService oauthService;

    public ShopifyOAuthController(ShopifyOAuthService oauthService) {
        this.oauthService = oauthService;
    }

    /** {@code withMarkets} (legacy install flow only): also ask for the optional read_markets on this Reconnect. */
    public record InitiateRequest(String shop, Boolean withMarkets) {}
    public record InitiateResponse(String consentUrl) {}

    /**
     * Path-1 initiate — RECONNECT only (App Store requirement 2.3.1, 2026-12-03): the shop is the tenant's own bound
     * shop, read on the server ({@link ShopifyOAuthService#initiateForBoundShop}). The body's {@code shop} is optional
     * and only ever checked against it (a different value → 409 SHOPIFY_SHOP_MISMATCH; no bound shop → 409
     * NO_LINKED_STORE: a new store is added by installing Traced from the Shopify App Store). JWT supplies the
     * tenant_id — it is NEVER read from the request body or query param.
     */
    @PostMapping("/api/v1/shopify/oauth/initiate")
    @PreAuthorize("hasRole('OWNER')")
    public ResponseEntity<InitiateResponse> initiate(
            @RequestBody(required = false) InitiateRequest req,
            @AuthenticationPrincipal CustomUserDetails principal) {
        // Path-1 is initiated from inside our own standalone SaaS (never embedded) — no host.
        ShopifyOAuthService.InitiatedConsent c =
            oauthService.initiateForBoundShop(principal.tenantId(), req == null ? null : req.shop());
        boolean withMarkets = req != null && Boolean.TRUE.equals(req.withMarkets());
        return ResponseEntity.ok(new InitiateResponse(oauthService.consentUrlFor(c.shopDomain(), c.nonce(), withMarkets)));
    }

    /**
     * Path-2 install: Shopify redirects merchants here from the App Store.
     * Verifies HMAC + timestamp freshness, generates state with tenant_id=NULL,
     * redirects to Shopify consent URL.
     */
    @GetMapping("/auth/shopify/install")
    public ResponseEntity<Void> install(@RequestParam Map<String, String> allParams) {
        try {
            return doInstall(allParams);
        } catch (Exception e) {
            return failureRedirect(e);
        }
    }

    private ResponseEntity<Void> doInstall(Map<String, String> allParams) {
        String shop = allParams.getOrDefault("shop", "");
        if (!shop.matches(SHOP_DOMAIN_PATTERN)) {
            throw new ShopifyOAuthException(
                ShopifyOAuthException.Code.SHOPIFY_HMAC_INVALID,
                "Invalid or missing shop domain",
                "نطاق المتجر غير صالح أو مفقود",
                HttpStatus.BAD_REQUEST);
        }
        // HMAC is only present when Shopify originates the request (App Store / admin redirect).
        // Direct browser installs (?shop=... with no hmac) skip this check — the callback
        // HMAC and single-use state nonce provide sufficient CSRF protection for the full flow.
        if (allParams.containsKey("hmac")) {
            if (!ShopifyHmacUtil.verifyOAuthParams(allParams, oauthService.getClientSecret())) {
                throw new ShopifyOAuthException(
                    ShopifyOAuthException.Code.SHOPIFY_HMAC_INVALID,
                    "HMAC validation failed",
                    "فشل التحقق من HMAC",
                    HttpStatus.UNAUTHORIZED);
            }
            checkTimestampFreshness(allParams);
        }

        // Capture host if Shopify provided it (e.g. a re-authorization triggered from an
        // already-open embedded session) so callback() can build a precise admin URL from it.
        // NOT guaranteed on a fresh/cold install — buildAdminAppUrl()'s shop-derived fallback
        // is what makes that case work regardless.
        String host  = allParams.get("host");
        String nonce = oauthService.initiateOAuth(null, shop, host);
        return ResponseEntity.status(HttpStatus.FOUND)
            .location(URI.create(oauthService.buildConsentUrl(shop, nonce)))
            .build();
    }

    /**
     * OAuth callback: HMAC → freshness → state → linkOrProvision → redirect.
     *
     * Param trust order:
     *   1. HMAC verified first (before any DB read).
     *   2. Timestamp freshness verified (300 s window, inside HMAC so tamper-proof).
     *   3. State consumed (atomic SELECT FOR UPDATE).
     *   4. linkOrProvision runs the decision tree and manages TenantContext internally.
     */
    @GetMapping("/auth/shopify/callback")
    public ResponseEntity<Void> callback(@RequestParam Map<String, String> allParams) {
        // Every failure — thrown (HMAC, freshness, state, token exchange, unexpected) or a
        // REJECTED_* outcome — ends in a 302 to the connections page with a fixed code, never
        // a bare JSON/status on a browser navigation. Decision logic below is unchanged.
        try {
            return doCallback(allParams);
        } catch (Exception e) {
            return failureRedirect(e);
        }
    }

    private ResponseEntity<Void> doCallback(Map<String, String> allParams) {
        String shop  = allParams.getOrDefault("shop", "");
        String state = allParams.getOrDefault("state", "");
        String code  = allParams.getOrDefault("code", "");

        if (!ShopifyHmacUtil.verifyOAuthParams(allParams, oauthService.getClientSecret())) {
            throw new ShopifyOAuthException(
                ShopifyOAuthException.Code.SHOPIFY_HMAC_INVALID,
                "HMAC validation failed",
                "فشل التحقق من HMAC",
                HttpStatus.UNAUTHORIZED);
        }
        checkTimestampFreshness(allParams);

        ShopifyOAuthService.StateRecord stateRec = oauthService.consumeState(state, shop);

        ShopifyOAuthService.LinkResult result = oauthService.linkOrProvision(stateRec, shop, code);

        // Where the browser goes next depends on how the flow started:
        //  - The state carries a Shopify `host` (an install started from inside the Shopify admin — the embedded
        //    app, kept so a config rollback to embedded = true still works): back into the Shopify admin
        //    embedded-app URL for every outcome, exactly as before (fix 2.3.3).
        //  - No host (the non-embedded install from the App URL, and every Reconnect from Settings — Shopify
        //    review 2.2.2): straight into Traced. Never back into the Shopify admin: that would open the App URL
        //    again and start another flow.
        if (stateRec.host() != null) {
            String embeddedReturn = oauthService.buildAdminAppUrl(shop, stateRec.host());
            return switch (result.outcome()) {
                case LINKED_NEW, LINKED_EXISTING -> ResponseEntity.status(HttpStatus.FOUND)
                    .location(URI.create(embeddedReturn))
                    .header("X-Store-Id", result.tenantId() != null ? result.tenantId().toString() : "")
                    .build();
                // Cold install created nothing (see ShopifyOAuthService.path2()): back into the embedded app,
                // whose onboarding signs the merchant up or connects an existing account (Build D). A store whose
                // row a Shopify-first open may not write (NOT_RELINKED) lands there too — its pause card.
                case NOT_LINKED, NOT_RELINKED -> ResponseEntity.status(HttpStatus.FOUND)
                    .location(URI.create(embeddedReturn))
                    .build();
                case REJECTED_CROSS_TENANT -> errorRedirect(BrowserError.SHOP_LINKED_ELSEWHERE);
                // Write-site backstop to the initiate()-time bound-shop guard.
                case REJECTED_SHOP_MISMATCH -> errorRedirect(BrowserError.SHOP_MISMATCH);
            };
        }

        String appUrl = oauthService.getAppUrl();
        return switch (result.outcome()) {
            // Reconnect from Settings (Path-1, a signed-in owner) → back to Connections.
            // A Shopify-first open of a linked shop (Path-2) → the app itself.
            case LINKED_NEW, LINKED_EXISTING -> ResponseEntity.status(HttpStatus.FOUND)
                .location(URI.create(stateRec.tenantId() != null
                    ? appUrl + "/settings?tab=connections"
                    : appUrl + "/"))
                .header("X-Store-Id", result.tenantId() != null ? result.tenantId().toString() : "")
                .build();
            // No Traced account owns the shop: the token was parked as a pending link. The nonce goes in the URL
            // FRAGMENT only — browsers never send a fragment to a server, so it never reaches a server log; the
            // page reads it and removes it from the address bar. Parking failed → nothing to continue with.
            case NOT_LINKED -> result.pendingLinkNonce() != null
                ? ResponseEntity.status(HttpStatus.FOUND)
                    .location(URI.create(appUrl + "/connect/shopify#link=" + result.pendingLinkNonce()))
                    .build()
                : errorRedirect(BrowserError.INSTALL_FAILED);
            // The shop's account exists but this open may not write its row (paused / custom app / bound to
            // another shop): nothing changed — Connections shows the store as it is, with its own Reconnect.
            case NOT_RELINKED -> ResponseEntity.status(HttpStatus.FOUND)
                .location(URI.create(appUrl + "/settings?tab=connections"))
                .build();
            case REJECTED_CROSS_TENANT -> errorRedirect(BrowserError.SHOP_LINKED_ELSEWHERE);
            case REJECTED_SHOP_MISMATCH -> errorRedirect(BrowserError.SHOP_MISMATCH);
        };
    }

    /**
     * Maps a thrown install/callback failure to its browser code. Server-side logging mirrors
     * what ApiExceptionHandler logged for the same exception before this redirect existed
     * (ShopifyOAuthException: nothing extra — the service already logs e.g. token-exchange
     * failures with the cause; DataAccessException / anything else: logged at ERROR).
     */
    private ResponseEntity<Void> failureRedirect(Exception e) {
        if (e instanceof ShopifyOAuthException oauthEx) {
            return errorRedirect(switch (oauthEx.code()) {
                case SHOPIFY_STATE_INVALID, SHOPIFY_REQUEST_EXPIRED -> BrowserError.INSTALL_EXPIRED;
                default -> BrowserError.INSTALL_FAILED;
            });
        }
        if (e instanceof DataAccessException dae) {
            log.error("Unexpected database error: {}", dae.getMostSpecificCause().getMessage());
        } else {
            log.error("Unhandled exception", e);
        }
        return errorRedirect(BrowserError.INSTALL_FAILED);
    }

    private ResponseEntity<Void> errorRedirect(BrowserError code) {
        return ResponseEntity.status(HttpStatus.FOUND)
            .location(URI.create(oauthService.getAppUrl()
                + "/settings?tab=connections&shopify_error=" + code.name()))
            .build();
    }

    // ---- private helpers -----------------------------------------------

    /**
     * Rejects requests with a Shopify timestamp older than 300 seconds.
     * The timestamp is inside the HMAC (tamper-proof), so freshness is meaningful
     * only after HMAC verification passes. Call this method AFTER verifyOAuthParams.
     */
    private void checkTimestampFreshness(Map<String, String> params) {
        String ts = params.get("timestamp");
        if (ts == null) {
            throw new ShopifyOAuthException(
                ShopifyOAuthException.Code.SHOPIFY_REQUEST_EXPIRED,
                "Missing timestamp parameter",
                "معامل الطابع الزمني مفقود",
                HttpStatus.BAD_REQUEST);
        }
        long epochSeconds;
        try {
            epochSeconds = Long.parseLong(ts);
        } catch (NumberFormatException e) {
            throw new ShopifyOAuthException(
                ShopifyOAuthException.Code.SHOPIFY_REQUEST_EXPIRED,
                "Invalid timestamp parameter",
                "معامل الطابع الزمني غير صالح",
                HttpStatus.BAD_REQUEST);
        }
        long ageSeconds = System.currentTimeMillis() / 1000 - epochSeconds;
        if (ageSeconds > TIMESTAMP_WINDOW_SECONDS || ageSeconds < -TIMESTAMP_WINDOW_SECONDS) {
            throw new ShopifyOAuthException(
                ShopifyOAuthException.Code.SHOPIFY_REQUEST_EXPIRED,
                "Request has expired — initiate OAuth again",
                "انتهت صلاحية الطلب — يرجى بدء OAuth من جديد",
                HttpStatus.BAD_REQUEST);
        }
    }
}
