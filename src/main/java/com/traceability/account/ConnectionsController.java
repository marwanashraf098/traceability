package com.traceability.account;

import com.traceability.identity.CustomUserDetails;
import com.traceability.integrations.bosta.CourierSimulation;
import com.traceability.integrations.shopify.StoreRepository;
import com.traceability.tenancy.TenantContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.sql.Timestamp;
import java.util.*;

/**
 * FR-1.2 / FR-4: Connection status for the onboarding connect-screen.
 *
 * Reports what ALREADY EXISTS:
 *   Shopify: POST /api/v1/shopify/connect (ShopifyController) — DEV-ONLY, public OAuth pending
 *            GET  /api/v1/shopify/stores  — lists connected stores
 *   Bosta:   POST /api/v1/bosta/connect  — wire API key
 *            PUT  /api/v1/bosta/settings — configure pickup/AWB settings
 *
 * This endpoint provides the UI-ready STATUS summary those connect actions produce.
 * No new connect/disconnect logic is added here — reuse the existing actions.
 */
@RestController
@RequestMapping("/api/v1/connections")
public class ConnectionsController {

    /**
     * App Store requirement 2.3.1 (2026-12-03): the only way to add a store is installing Traced from its Shopify App
     * Store listing — the card's / onboarding gate's "Install from the Shopify App Store" button. Blank = no button
     * (the screens say where to install from). Replaces customAppAvailable + shopifySetup (the custom-app wizard,
     * which asked for a shop domain).
     */
    @Value("${shopify.app-store-listing-url:}")
    private String appStoreListingUrl;

    /**
     * Whether this store is offered the custom-app → official OAuth upgrade. The rule lives in
     * {@link ShopifyUpgradeRollout} (shared with GET /me's app-wide notice); kept here for its existing tests.
     */
    static boolean upgradeOffered(boolean oauthAvailable, String shopsCsv, String shopDomain) {
        return ShopifyUpgradeRollout.offered(oauthAvailable, shopsCsv, shopDomain);
    }

    /**
     * Shopify-native returns S1 (widened R1, 2026-12-06): show the owner "Approve Traced's new Shopify permissions"
     * while the connected store hasn't granted every declared scope. OFF until `shopify app deploy` has released them — before
     * that a merchant has nothing to approve.
     */
    @Value("${shopify.new-scopes-notice:false}")
    private boolean newScopesNotice;

    private com.traceability.integrations.shopify.ShopifyOAuthService oauthService;

    @org.springframework.beans.factory.annotation.Autowired
    public void setOauthService(com.traceability.integrations.shopify.ShopifyOAuthService oauthService) {
        this.oauthService = oauthService;
    }

    /**
     * The owner's notice (null = none): the store is a connected OAuth (App Store) store whose stored scopes lack ANY
     * scope Traced declares (`shopify.scopes` = shopify.app.toml; R1 2026-12-06 — was the S1 returns read scopes only).
     * Same rule as the token re-exchange guard, `ShopifyOAuthService.scopesMatch` (write_X covers read_X). Opening the
     * app in Shopify admin shows Shopify's own approval prompt. Custom-app stores configure scopes on their own app —
     * never offered.
     */
    static boolean newPermissionsNeeded(boolean noticeOn, String role, StoreRepository.Store store,
                                        String declaredScopes) {
        return noticeOn && ownerOfOauthStore(role, store) && declaredScopes != null
            && !com.traceability.integrations.shopify.ShopifyOAuthService.scopesMatch(store.accessTokenScopes(),
                                                                                      declaredScopes);
    }

    /**
     * L1b-2 (approved 2026-11-16) — the OPTIONAL scope read_markets, asked only on a MARKET-DRIVEN store that hasn't
     * granted it (owner, connected OAuth store): it lets Traced read whether Traced Main is in the store's shipping
     * rates. OFF until `shopify app deploy` has released optional_scopes = ["read_markets"] (before that Shopify has
     * nothing to grant). Opening the app does NOT ask for an optional scope — only the request URL does.
     */
    static boolean marketsScopeNeeded(boolean requestOn, String role, StoreRepository.Store store, String shippingModel) {
        return requestOn && ownerOfOauthStore(role, store) && "market_driven".equals(shippingModel)
            && !com.traceability.integrations.shopify.ShopifyGateway.isScopeGranted("read_markets", store.accessTokenScopes());
    }

    private static boolean ownerOfOauthStore(String role, StoreRepository.Store store) {
        return "owner".equalsIgnoreCase(role) && store != null
            && "connected".equals(store.status()) && "oauth".equals(store.connectionType());
    }

    @Value("${shopify.markets-scope-request:false}")
    private boolean marketsScopeRequest;

    private final JdbcTemplate       jdbc;
    private final TransactionTemplate tx;
    private final StoreRepository    storeRepository;
    private final ShopifyUpgradeRollout upgradeRollout;
    private final com.traceability.inventory.ShopifyInventoryService inventory;

    public ConnectionsController(JdbcTemplate jdbc, PlatformTransactionManager txm, StoreRepository storeRepository,
                                 ShopifyUpgradeRollout upgradeRollout,
                                 com.traceability.inventory.ShopifyInventoryService inventory) {
        this.jdbc = jdbc;
        this.tx   = new TransactionTemplate(txm);
        this.storeRepository = storeRepository;
        this.upgradeRollout  = upgradeRollout;
        this.inventory       = inventory;
    }

    /**
     * GET /api/v1/connections
     *
     * Returns connection status for all integration types the tenant has configured.
     * Response shape:
     * {
     *   "shopify": { "connected": bool, "storeId": str|null, "shopDomain": str|null,
     *                "connectionType": "oauth"|"custom_app"|"custom_app_cc"|null,
     *                "status": "connected"|"needs_reauth"|"error"|"disconnected",
     *                "importStatus": str|null, "lastSyncAt": str|null,
     *                "locationState": "active"|"inactive"|"deleted"|null,   // the Traced location in Shopify (V196)
     *                "tracedMainShipping": TracedShippingReadiness value|null, "tracedLocationNumber": str|null,  // L1b-1
     *                "resendableFailed": int },   // updates "Re-send failed updates" would send (owner action)
     *   "bosta":   { "connected": bool, "businessName": str|null, "pickupMode": str|null,
     *                "awbFormat": str|null, "awbLang": str|null, "simulated": bool },
     *   "oauthAvailable": bool,   // per store: SHOPIFY_OAUTH_AVAILABLE && rollout list (upgradeOffered)
     *   "appStoreListingUrl": str|null   // SHOPIFY_APP_STORE_LISTING_URL (2.3.1: the only way to add a store)
     * }
     *
     * FR-3.1: unified — previously "shopify" (picked without regard to connection_type)
     * and "shopifyCustomApp" (connection_type IN ('custom_app','custom_app_cc')) were two
     * independent queries that could both report the SAME store row when a tenant's only
     * store happened to be a custom-app connection, misrepresenting it as also OAuth-style
     * connected. This endpoint now picks the tenant's single row directly, in every
     * connection_type — with ShopifySameShopGuard as the write-side invariant.
     *
     * Shop binding (review mode S1, 2026-10-03): a real tenant is bound to its shop for good —
     * even after disconnecting, it can only reconnect that same shop_domain
     * (ShopifySameShopGuard), so it holds at most one row. Only a simulated-courier tenant
     * (review mode) may hold disconnected old rows next to an active one. The pick below is
     * ORDER BY (status <> 'disconnected') DESC — any non-disconnected row wins outright over a
     * disconnected one — THEN last_sync_at DESC NULLS LAST as the tiebreak, which keeps such a
     * stale row from ever shadowing the active connection.
     *
     * Review mode: "bosta.simulated" is true for a simulated-courier tenant (V130), which then
     * reports connected without any courier row; disconnected Shopify rows are hidden for it.
     */
    @GetMapping
    @PreAuthorize("hasAnyRole('OWNER','MANAGER')")
    public Map<String, Object> status(@AuthenticationPrincipal CustomUserDetails principal) {
        UUID tenantId = principal.tenantId();

        return TenantContext.runAs(tenantId, () -> tx.execute(s -> {
            // Review mode (V130): a simulated-courier tenant.
            boolean simulated = CourierSimulation.isSimulated(jdbc, tenantId);

            // Shopify — the tenant's single row (StoreRepository.findByTenant: preferring
            // status='connected', then any other non-disconnected row, then a disconnected
            // one last — any connection_type). Uses the SAME pick as
            // StoreRepository.findActiveStoreByTenant(), which every job/service now goes
            // through, so the UI and background jobs always agree on "the store". Unlike
            // findActiveStoreByTenant(), this deliberately keeps a disconnected result
            // (rather than mapping it to empty) — the UI must still render the
            // disconnected/attention state with the stale domain when that's the only row.
            Map<String, Object> shopify = new LinkedHashMap<>();
            Optional<StoreRepository.Store> storeOpt = storeRepository.findByTenant(tenantId);
            // Review mode: a simulated tenant's disconnected rows (its placeholder store, past
            // review rounds' stores) don't bind it (ShopifySameShopGuard), so they aren't shown
            // either — the card shows the plain "connect a store" state.
            if (simulated && storeOpt.isPresent() && "disconnected".equals(storeOpt.get().status())) {
                storeOpt = Optional.empty();
            }
            if (storeOpt.isEmpty()) {
                shopify.put("connected",      false);
                shopify.put("storeId",        null);
                shopify.put("shopDomain",     null);
                shopify.put("connectionType", null);
                shopify.put("status",         "disconnected");
                shopify.put("importStatus",   null);
                shopify.put("lastSyncAt",     null);
            } else {
                StoreRepository.Store store = storeOpt.get();
                shopify.put("connected",      "connected".equals(store.status()));
                shopify.put("storeId",        store.id().toString());
                shopify.put("shopDomain",     store.shopDomain());
                shopify.put("connectionType", store.connectionType());
                shopify.put("status",         store.status());
                shopify.put("importStatus",   store.importStatus());
                shopify.put("lastSyncAt",     store.lastSyncAt() != null ? Timestamp.from(store.lastSyncAt()) : null);
                // The owner's "Approve Traced's new Shopify permissions" (generalised, L1b-2): the returns scopes (opening
                // the app asks for required scopes) and/or the optional read_markets (only its request URL asks for it).
                if (oauthService != null) {
                    Map<String, Object> perms = new LinkedHashMap<>();
                    // Non-embedded (legacy install flow, Shopify review 2.2.2): opening the app in the Shopify admin
                    // and the optional_scopes URL ask for nothing any more — both become the owner's Reconnect
                    // (POST /shopify/oauth/initiate, withMarkets for read_markets). Managed install: unchanged.
                    boolean legacy = oauthService.legacyInstallFlow();
                    if (newPermissionsNeeded(newScopesNotice, principal.role(), store, oauthService.declaredScopes())) {
                        if (legacy) perms.put("reconnect", true);
                        else perms.put("openAppUrl", oauthService.buildAdminAppUrl(store.shopDomain(), null));
                    }
                    List<String> model = jdbc.queryForList(
                        "SELECT shopify_shipping_model FROM locations WHERE tenant_id = ? AND is_fulfillment = true " +
                        "  AND shopify_sync_status = 'linked' LIMIT 1", String.class, tenantId);
                    if (marketsScopeNeeded(marketsScopeRequest, principal.role(), store, model.isEmpty() ? null : model.get(0))) {
                        if (legacy) perms.put("marketsReconnect", true);
                        else perms.put("marketsRequestUrl", oauthService.buildOptionalScopesUrl(store.shopDomain(), "read_markets"));
                    }
                    if (!perms.isEmpty()) shopify.put("newPermissions", perms);
                }
            }
            // The Traced location in Shopify (2026-10-30): its state (null without a linked main warehouse) and the
            // updates that used up their attempts on it — the card's warning and its owner "Re-send failed updates".
            List<String> locationState = jdbc.queryForList(
                "SELECT shopify_location_state FROM locations WHERE tenant_id = ? AND is_fulfillment = true " +
                "  AND shopify_sync_status = 'linked'", String.class, tenantId);
            shopify.put("locationState",    locationState.isEmpty() ? null : locationState.get(0));
            // L1b-1 (2026-11-15): can Traced Main ship online orders — THE rule, TracedShippingReadiness.SQL (null without
            // a linked main warehouse) — and its numeric Shopify id for the owner's "Open the location" link.
            List<Map<String, Object>> shipping = jdbc.queryForList(
                "SELECT " + com.traceability.inventory.TracedShippingReadiness.SQL + " AS readiness, " +
                "       regexp_replace(l.shopify_location_id, '^.*/', '') AS location_number, " +
                "       l.shopify_shipping_model AS model, l.shopify_market_shipping_covered_by AS covered_by, " +
                "       to_json(l.shopify_market_shipping_missing)::text AS missing, " +
                "       l.shopify_market_shipping_status AS market_status, " +
                "       l.shopify_market_shipping_checked_at AS market_checked_at, " +
                "       regexp_replace(l.shopify_delivery_profile_id, '^.*/', '') AS profile_number " +
                "FROM locations l WHERE l.tenant_id = ? AND l.is_fulfillment = true AND l.shopify_sync_status = 'linked' " +
                "  AND l.shopify_location_id IS NOT NULL", tenantId);
            shopify.put("tracedMainShipping", shipping.isEmpty() ? null : shipping.get(0).get("readiness"));
            shopify.put("tracedLocationNumber", shipping.isEmpty() ? null : shipping.get(0).get("location_number"));
            // L1b-2: which wording (legacy "shipping profile" / market-driven "shipping rates"), what covers it, the
            // other markets that miss it (info), and the General profile's number for the legacy deep link.
            shopify.put("tracedShippingModel", shipping.isEmpty() ? null : shipping.get(0).get("model"));
            shopify.put("tracedCoveredBy", shipping.isEmpty() ? null : shipping.get(0).get("covered_by"));
            shopify.put("tracedNotAddedFor", shipping.isEmpty() ? List.of() : missingList((String) shipping.get(0).get("missing")));
            shopify.put("deliveryProfileNumber", shipping.isEmpty() ? null : shipping.get(0).get("profile_number"));
            // L1b-2 fix (2026-11-17): what the market read said (TracedMarketCheck) — the gate's words under the
            // instruction. Without it the gate showed "can't check from here" for a store Traced had read in full.
            String scopes = storeOpt.map(StoreRepository.Store::accessTokenScopes).orElse(null);
            shopify.put("tracedMarketCheck", shipping.isEmpty() ? null : com.traceability.inventory.TracedMarketCheck.of(
                (String) shipping.get(0).get("market_status"), shipping.get(0).get("market_checked_at"), scopes));
            shopify.put("resendableFailed", inventory.countLocationFailures(tenantId));

            // Bosta — active courier account. Review mode: a simulated tenant has no courier
            // row (V130 trigger) and reports connected + simulated, never touching Bosta.
            Map<String, Object> bosta = simulated ? simulatedBosta() : jdbc.query(
                "SELECT business_ref, pickup_mode, awb_format, awb_lang, status " +
                "FROM courier_accounts " +
                "WHERE tenant_id = ? AND provider = 'bosta' AND status = 'active' LIMIT 1",
                rs -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    if (!rs.next()) {
                        m.put("connected",    false);
                        m.put("businessName", null);
                        m.put("pickupMode",   null);
                        m.put("awbFormat",    null);
                        m.put("awbLang",      null);
                    } else {
                        m.put("connected",    true);
                        m.put("businessName", rs.getString("business_ref"));
                        m.put("pickupMode",   rs.getString("pickup_mode"));
                        m.put("awbFormat",    rs.getString("awb_format"));
                        m.put("awbLang",      rs.getString("awb_lang"));
                    }
                    m.put("simulated", false);
                    return m;
                }, tenantId);

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("shopify",            shopify);
            result.put("bosta",              bosta);
            result.put("oauthAvailable",     upgradeRollout.offered((String) shopify.get("shopDomain")));
            result.put("appStoreListingUrl", appStoreListingUrl == null || appStoreListingUrl.isBlank()
                ? null : appStoreListingUrl.trim());
            return result;
        }));
    }

    private static Map<String, Object> simulatedBosta() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("connected",    true);
        m.put("businessName", null);
        m.put("pickupMode",   null);
        m.put("awbFormat",    null);
        m.put("awbLang",      null);
        m.put("simulated",    true);
        return m;
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    /** shopify_market_shipping_missing as to_json text → a list of market names (empty on null / anything odd). */
    static List<String> missingList(String json) {
        if (json == null || json.isBlank() || "null".equals(json)) return List.of();
        try {
            return List.of(JSON.readValue(json, String[].class));
        } catch (Exception e) {
            return List.of();
        }
    }
}
