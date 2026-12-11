package com.traceability.integrations.shopify;

import com.traceability.tenancy.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * Shopify review 2.2.2 (non-embedded app) — what to do when Shopify sends a merchant to the App URL
 * ({@code GET|POST /?shop=…&hmac=…&timestamp=…[&host=…]}, no {@code embedded} parameter): after an install, and
 * every time the merchant opens Traced from the Shopify admin sidebar. ONE decision, read-only except for the
 * stored-token check's needs_reauth mark:
 *
 * <ol>
 *   <li>HMAC, freshness (300 s) or the shop's shape fails → {@link Decision#LANDING} (the landing page, nothing
 *       echoed).</li>
 *   <li>No Traced account holds the shop → {@link Decision#START_FLOW} (OAuth; the callback parks a pending
 *       link).</li>
 *   <li>The store row was disconnected by Shopify's app/uninstalled, is an OAuth row and the shop is not bound
 *       to a different shop's account → START_FLOW (a reinstall: the callback relinks it). Any other disconnected
 *       row (the owner's pause, NULL, custom app) → {@link Decision#OPEN_APP} — nothing is started for it.</li>
 *   <li>A custom-app row ({@code connection_type <> 'oauth'}) → OPEN_APP: it upgrades only through Settings.</li>
 *   <li>needs_reauth, no refresh token, or the stored scopes don't cover the declared ones → START_FLOW.</li>
 *   <li>Connected: one {@code shop { id }} call with the stored token ({@link ShopifyGateway#checkStoredToken}).
 *       401 → the store is marked needs_reauth and START_FLOW; a shop id → OPEN_APP; anything else (timeout,
 *       5xx) → OPEN_APP, no flow.</li>
 * </ol>
 *
 * START_FLOW: SpaController writes an OAuth state with no host and sends the browser straight to Shopify's consent
 * page, so the callback returns the merchant to Traced itself, not into the Shopify admin. The shop is never typed by
 * a merchant (requirement 2.3.1). Never logs a token.
 */
@Service
public class ShopifyAppEntryService {

    private static final Logger log = LoggerFactory.getLogger(ShopifyAppEntryService.class);

    static final long FRESHNESS_SECONDS = 300;
    private static final String SHOP_DOMAIN_PATTERN = "[a-zA-Z0-9][a-zA-Z0-9-]*\\.myshopify\\.com";
    private static final String UNINSTALLED = "app_uninstalled";

    public enum Decision { START_FLOW, OPEN_APP, LANDING }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate readTx;
    private final ShopifyOAuthService oauthService;
    private final ShopifyTokenProvider tokenProvider;
    private final ShopifyGateway gateway;
    private final ShopifySameShopGuard sameShopGuard;

    public ShopifyAppEntryService(JdbcTemplate jdbc, PlatformTransactionManager txm, ShopifyOAuthService oauthService,
                                  ShopifyTokenProvider tokenProvider, ShopifyGateway gateway,
                                  ShopifySameShopGuard sameShopGuard) {
        this.jdbc = jdbc;
        this.readTx = new TransactionTemplate(txm);
        this.readTx.setReadOnly(true);
        this.oauthService = oauthService;
        this.tokenProvider = tokenProvider;
        this.gateway = gateway;
        this.sameShopGuard = sameShopGuard;
    }

    private record StoreSnap(UUID id, String status, String connectionType, boolean hasRefresh, String scopes,
                             String disconnectReason) {}

    /** The decision for one App URL request; {@code params} = every query / form parameter (first value each). */
    public Decision decide(Map<String, String> params) {
        String shop = params.get("shop");
        if (shop == null || !shop.matches(SHOP_DOMAIN_PATTERN) || params.get("hmac") == null) {
            log.info("Shopify app entry: unsigned or malformed request → landing");
            return Decision.LANDING;
        }
        if (!ShopifyHmacUtil.verifyOAuthParams(params, oauthService.getClientSecret())) {
            log.info("Shopify app entry: HMAC mismatch → landing");
            return Decision.LANDING;
        }
        if (!fresh(params.get("timestamp"))) {
            log.info("Shopify app entry: stale or missing timestamp → landing");
            return Decision.LANDING;
        }
        String shopDomain = shop.toLowerCase();
        try {
            Decision d = decideForShop(shopDomain);
            log.info("Shopify app entry: shop={} decision={}", shopDomain, d);
            return d;
        } catch (RuntimeException e) {
            // Never strand the merchant on an error page: Traced itself shows the right state.
            log.warn("Shopify app entry: shop={} decision failed ({}) → open the app", shopDomain,
                e.getClass().getSimpleName());
            return Decision.OPEN_APP;
        }
    }

    private Decision decideForShop(String shopDomain) {
        UUID owner = oauthService.ownerOfShop(shopDomain);
        if (owner == null) return Decision.START_FLOW;

        StoreSnap snap = TenantContext.runAs(owner, () -> readTx.execute(s -> jdbc.query(
            "SELECT id, status::text AS status, connection_type, (refresh_token_encrypted IS NOT NULL) AS has_refresh, " +
                "access_token_scopes, disconnect_reason FROM stores WHERE tenant_id = ? AND shop_domain = ?",
            rs -> rs.next() ? new StoreSnap((UUID) rs.getObject("id"), rs.getString("status"),
                rs.getString("connection_type"), rs.getBoolean("has_refresh"), rs.getString("access_token_scopes"),
                rs.getString("disconnect_reason")) : null,
            owner, shopDomain)));
        if (snap == null) return Decision.START_FLOW;

        boolean oauth = "oauth".equals(snap.connectionType() != null ? snap.connectionType() : "oauth");
        if ("disconnected".equals(snap.status())) {
            boolean reinstall = oauth && UNINSTALLED.equals(snap.disconnectReason())
                && !TenantContext.runAs(owner, () -> sameShopGuard.isDifferentShop(owner, shopDomain));
            return reinstall ? Decision.START_FLOW : Decision.OPEN_APP;
        }
        if (!oauth) return Decision.OPEN_APP;
        if ("needs_reauth".equals(snap.status()) || !snap.hasRefresh()
            || !ShopifyOAuthService.scopesMatch(snap.scopes(), oauthService.declaredScopes())) {
            return Decision.START_FLOW;
        }

        String token;
        try {
            token = TenantContext.runAs(owner, () -> tokenProvider.getValidToken(snap.id()));
        } catch (ShopifyStoreNeedsReauthException e) {
            return Decision.START_FLOW;
        } catch (RuntimeException e) {
            return Decision.OPEN_APP;
        }
        ShopifyGateway.StoredTokenCheck check = gateway.checkStoredToken(shopDomain, token);
        if (check == ShopifyGateway.StoredTokenCheck.INVALID) {
            TenantContext.runAs(owner, () -> { tokenProvider.markNeedsReauth(snap.id()); return null; });
            log.info("Shopify app entry: shop={} stored token refused (401) → needs_reauth", shopDomain);
            return Decision.START_FLOW;
        }
        return Decision.OPEN_APP;
    }

    private static boolean fresh(String ts) {
        if (ts == null) return false;
        try {
            return Math.abs(Instant.now().getEpochSecond() - Long.parseLong(ts)) <= FRESHNESS_SECONDS;
        } catch (NumberFormatException e) {
            return false;
        }
    }
}
