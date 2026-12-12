package com.traceability.integrations.shopify;

import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Abstraction over the Shopify Admin API. Implementations handle HTTP,
 * retries, and throttle backoff; callers work with typed records.
 *
 * All method parameters are per-call (shop domain + token) so this bean
 * is stateless and safe to share across tenant requests.
 */
public interface ShopifyGateway {

    // ---- model records --------------------------------------------------

    record ProductPage(List<Product> products, boolean hasNextPage, String endCursor) {}

    record Product(String gid, String title, String status, String imageUrl, List<Variant> variants) {}

    /** inventoryItemGid: the variant's InventoryItem GID when the query returned it (V120), else null. */
    record Variant(String gid, String sku, String title, BigDecimal price, String inventoryItemGid) {
        public Variant(String gid, String sku, String title, BigDecimal price) {
            this(gid, sku, title, price, null);
        }
    }

    record OrderPage(List<Order> orders, boolean hasNextPage, String endCursor) {}

    /**
     * shippingAddress is kept as a raw JsonNode — column type is jsonb and the
     * structure is Shopify-specific; mapping to a record adds no value here.
     * tags and raw are stored verbatim for auditing and future webhook reconciliation.
     * Build B (V144): customerName / customerPhone / shippingAddress are NOT read — UPSERT_ORDER takes the
     * customer's name, phone and address from {@code raw} with the shared SQL precedence. They stay in the
     * record only so its existing callers compile; the HTTP gateway leaves them null.
     */
    record Order(
            String   gid,
            String   name,
            String   customerName,
            String   customerPhone,
            JsonNode shippingAddress,
            String   displayFinancialStatus,
            List<String> paymentGateways,
            BigDecimal   totalPrice,
            List<LineItem> lineItems,
            Instant  createdAt,
            JsonNode raw) {}

    /**
     * One imported order line. {@code quantity} is Shopify's ordered quantity (refunded / removed units
     * included); {@code currentQuantity} excludes them — an order edit keeps a removed line with
     * currentQuantity 0. Serialised into order_items.raw as {@code current_quantity} (the REST key, so
     * V149's current_qty fills); left out when unknown.
     */
    record LineItem(String gid, int quantity, String variantGid,
                    @com.fasterxml.jackson.annotation.JsonProperty("current_quantity")
                    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                    Integer currentQuantity,
                    /*
                     * Portal fees F0: discountedUnitPriceAfterAllDiscountsSet.shopMoney.amount — the unit price after
                     * every discount — as Shopify's decimal text (null when not asked for / unreadable). Serialised
                     * as 'paid_unit_price', NEVER 'price' (V149's analytics columns read that key); read only
                     * through order_line_paid_unit_price (V208).
                     */
                    @com.fasterxml.jackson.annotation.JsonProperty("paid_unit_price")
                    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                    String paidUnitPrice) {
        public LineItem(String gid, int quantity, String variantGid) {
            this(gid, quantity, variantGid, null, null);
        }

        public LineItem(String gid, int quantity, String variantGid, Integer currentQuantity) {
            this(gid, quantity, variantGid, currentQuantity, null);
        }

        /** The quantity Traced stores: the current quantity, else the ordered one. */
        public int storedQuantity() {
            return currentQuantity != null ? Math.max(currentQuantity, 0) : quantity;
        }
    }

    // ---- P4c: the returns portal's on-demand lookup of a pre-connect order ----

    /**
     * Orders whose name is the typed number (at most 2 — the caller needs exactly one). Each Order's
     * {@code raw} is the GraphQL node: name, createdAt, line items (variant id, quantity,
     * currentQuantity), fulfillments' tracking numbers, payment fields, and the customer fields this
     * store's token may read (the import's tier: shipping / billing address, customer — NEVER email).
     * {@code customerPhoneReadable} is false when the token can read no customer field at all (tier
     * NONE): the portal then can't check the phone and must not use the order. {@code deniedTiers}: the
     * tiers that answered ACCESS_DENIED on this call (diagnostics only — empty when the tier came from
     * the cache).
     */
    record PortalOrderSearch(List<Order> orders, boolean customerPhoneReadable, List<String> deniedTiers) {
        public PortalOrderSearch(List<Order> orders, boolean customerPhoneReadable) {
            this(orders, customerPhoneReadable, List.of());
        }
    }

    default PortalOrderSearch findOrdersByName(String shopDomain, String token, String typedNumber) {
        throw new UnsupportedOperationException("findOrdersByName");
    }

    /**
     * The oldest order Shopify still returns to this token (orders sorted by creation, first 1) — with
     * read_orders only, roughly the last 60 days. Only {@code name} and {@code createdAt} are used.
     */
    default java.util.Optional<Order> oldestOrder(String shopDomain, String token) {
        throw new UnsupportedOperationException("oldestOrder");
    }

    // ---- token records --------------------------------------------------

    /**
     * Returned by exchangeCode and refreshAccessToken.
     * refreshToken and both expiresIn fields are present only when expiring=1 was sent.
     */
    record TokenResponse(
            String accessToken,
            String refreshToken,          // plaintext shprt_...; null if non-expiring (shouldn't happen)
            long   expiresIn,             // seconds until access token expires (typically 3600)
            long   refreshTokenExpiresIn, // seconds until refresh token expires (typically 7776000)
            String grantedScopes          // comma-separated scope list from Shopify's response; null for CC
    ) {}

    // ---- operations -----------------------------------------------------

    /** Validates credentials by fetching the shop resource. Returns the shop name. */
    String validateShop(String shopDomain, String token);

    /** Fetches one page of active products with their variants. cursor=null for first page. */
    ProductPage fetchProductsPage(String shopDomain, String token, String cursor);

    /** Fetches one page of orders created after createdAfter (ISO-8601). cursor=null for first page. */
    OrderPage fetchOrdersPage(String shopDomain, String token, String cursor, String createdAfter);

    /**
     * Exchanges an OAuth authorization code for an expiring offline access token.
     * Sends expiring=1 so Shopify returns both an access token (1 h) and a refresh token (90 d).
     *
     * @param shopDomain the merchant's shop domain (e.g. "store.myshopify.com")
     * @param code       the authorization code from the callback query param
     * @return TokenResponse with access token, refresh token, and both expiry durations
     * @throws ShopifyException on non-200 response or missing access_token field
     */
    TokenResponse exchangeCode(String shopDomain, String code);

    /**
     * Obtains a fresh access token using the single-use rotating refresh token.
     * Shopify issues a new refresh token on each call; the old one is immediately invalidated.
     * Must be called under a SELECT FOR UPDATE on the stores row to prevent concurrent rotation.
     *
     * @param shopDomain   the merchant's shop domain
     * @param refreshToken the current plaintext refresh token (shprt_...)
     * @return new TokenResponse — both tokens and expiry durations from Shopify's response
     * @throws ShopifyStoreNeedsReauthException on permanent failure (4xx / invalid_grant)
     * @throws ShopifyTransientException        on transient failure (5xx / timeout / connection reset)
     */
    TokenResponse refreshAccessToken(String shopDomain, String refreshToken);

    /**
     * Best-effort revoke of an offline access token — DELETE /admin/api_permissions/current.json.
     * Callers must treat this as fire-and-forget: a failure (4xx/5xx/timeout) must never block
     * or reverse a local disconnect that has already committed. No retry, no state change here —
     * the caller decides what "best-effort" means at the call site.
     */
    void revokeAccessToken(String shopDomain, String token);

    // ---- OAuth Day 2 additions ------------------------------------------

    /** Shop info returned by the Shopify /admin/api/{v}/shop.json resource. */
    record ShopInfo(
            String email,    // merchant's shop contact email; may be null if not set
            String name,     // store display name
            String timezone  // IANA timezone e.g. "Africa/Cairo"
    ) {}

    /**
     * Fetches the Shopify shop resource to retrieve merchant email, name, and timezone.
     * Called only on the Path-2-new provisioning branch. Shop owner email is merchant
     * metadata (the Shop resource), not customer PII — no Shopify PCD gate required.
     *
     * @param shopDomain the merchant's shop domain
     * @param token      the raw (plaintext) offline access token
     * @return ShopInfo — email may be null if absent from the shop resource
     * @throws ShopifyException on non-200 response or missing shop field
     */
    ShopInfo fetchShop(String shopDomain, String token);

    // ---- Modern install flow: session-token exchange --------------------

    /**
     * Exchanges a Shopify App Bridge session token for an offline access token using
     * Shopify's token-exchange grant type. Used by the modern embedded install flow
     * (use_legacy_install_flow=false) where no auth-code callback runs.
     *
     * POST /admin/oauth/access_token with:
     *   grant_type         = urn:ietf:params:oauth:grant-type:token-exchange
     *   subject_token      = sessionToken (the raw HS256 JWT from Authorization: Bearer)
     *   subject_token_type = urn:ietf:params:oauth:token-type:id_token
     *
     * Uses tokenRestClient (5s connect / 10s read) — never the main restClient.
     *
     * @throws ShopifySessionTokenExchangeException on 4xx from Shopify (token rejected).
     *         Does NOT imply the refresh token is invalid — do NOT mark needs_reauth.
     * @throws ShopifyTransientException            on 5xx or network timeout.
     */
    TokenResponse exchangeSessionToken(String shopDomain, String sessionToken);

    // ---- OAuth Day 3 additions ------------------------------------------

    /**
     * Registers a webhook subscription via the webhookSubscriptionCreate GraphQL mutation.
     * If the topic+callbackUrl combination is "already taken", returns silently (idempotent).
     *
     * @param shopDomain  the merchant's myshopify.com domain
     * @param token       the raw (plaintext) offline access token
     * @param topic       Shopify topic string e.g. "orders/create"
     * @param callbackUrl the HTTPS endpoint Shopify will POST to
     * @throws ShopifyException on non-recoverable errors (auth failure, bad domain, etc.)
     */
    void registerWebhook(String shopDomain, String token, String topic, String callbackUrl);

    /** A registered Shopify webhook subscription. */
    record WebhookSubscription(String gid, String topic, String callbackUrl) {}

    /**
     * Build C: forget the cached orders-import PII tier for this shop (ShopifyHttpGateway caches the token's
     * scopes for an hour). Called on every connect / reconnect / token swap, so an upgraded store gets the
     * customer tier on its very next import. No-op for gateways without a cache.
     */
    default void forgetOrderPiiTier(String shopDomain) { }

    /**
     * "Find your store" typo check for a normalised {@code <handle>.myshopify.com} (ShopifyStoreExistence):
     * NOT_FOUND only on Shopify's clear 404; anything else — including null from a test mock — lets the
     * merchant through.
     */
    default ShopifyStoreExistence.Result checkStoreExists(String shopDomain) {
        return ShopifyStoreExistence.Result.INCONCLUSIVE;
    }

    /** Outcome of {@link #checkStoredToken}: does Shopify still accept the stored token? */
    enum StoredTokenCheck { VALID, INVALID, UNKNOWN }

    /**
     * Shopify review 2.2.2 (non-embedded app): one cheap Admin API call ({@code shop { id }}) with the stored
     * token, made when a merchant opens Traced from the Shopify admin. ONE attempt, no retry, short timeouts.
     * INVALID only on HTTP 401 (Shopify refused the token); VALID only on a 2xx carrying a shop id; anything
     * else (timeout, 5xx, 403, unreadable body) is UNKNOWN. Never logs the token or the body.
     */
    default StoredTokenCheck checkStoredToken(String shopDomain, String token) {
        return StoredTokenCheck.UNKNOWN;
    }

    /**
     * Lists all webhook subscriptions for the store (up to 100).
     * Used to detect stale subscriptions owned by a different app before re-registering.
     */
    List<WebhookSubscription> listWebhookSubscriptions(String shopDomain, String token);

    /**
     * Deletes a webhook subscription by its GID.
     * Logs but does not throw on userErrors (e.g. already deleted by the time we call this).
     */
    void deleteWebhookSubscription(String shopDomain, String token, String subscriptionGid);

    /**
     * Exchanges Client ID + Client Secret for a short-lived access token via
     * Shopify's client-credentials grant (Dev Dashboard custom apps, post-Jan 2026).
     * Token lifetime is always 86399 seconds (~24 hours). No refresh_token is issued.
     *
     * @throws ShopifyStoreNeedsReauthException on 4xx (shop_not_permitted, application_cannot_be_found, etc.)
     * @throws ShopifyTransientException on 5xx or network failure
     */
    TokenResponse exchangeClientCredentials(String shopDomain, String clientId, String clientSecret);

    /**
     * Reads the real granted access scopes for a token via GET /admin/oauth/access_scopes.json.
     * This endpoint introspects the TOKEN itself, not how it was issued — it works identically
     * for OAuth-issued and client-credentials-issued (custom_app_cc) tokens. This is the only
     * way to know a CC token's granted scopes, since the client-credentials exchange response
     * body has no scope field (unlike the OAuth code exchange).
     *
     * @return comma-separated scope handles (e.g. "read_products,write_inventory"), or null if
     *         the call fails for any reason (network, invalid token). Callers must treat null as
     *         "unknown" — never persist null over a previously-known-good scope string.
     */
    String fetchGrantedScopes(String shopDomain, String token);

    // ---- FR-17: inventory sync ------------------------------------------

    /**
     * Resolves the Shopify inventoryItem GID for a product variant GID.
     * Uses the already-granted read_products scope — no new scope required.
     *
     * @param shopDomain the merchant's myshopify.com domain
     * @param token      plaintext offline access token
     * @param variantGid Shopify variant GID e.g. "gid://shopify/ProductVariant/12345"
     * @return inventoryItem GID e.g. "gid://shopify/InventoryItem/67890"
     * @throws ShopifyException if the variant is not found or the field is missing
     */
    String resolveInventoryItemId(String shopDomain, String token, String variantGid);

    // ---- FR-17 v2: increment-only inventory sync ------------------------

    /**
     * Activates an inventoryItem at a location via inventoryActivate. New Shopify
     * locations start with no active inventory items — this must run before any
     * quantity write lands there. Idempotent: an "already active" userError is
     * swallowed, not thrown.
     *
     * @param idempotencyKey the mutation-level @idempotent key (mandatory as of API 2026-04). Since Part D P2
     *                       (2026-11-08) every caller sends a FRESH key per activation
     *                       ({@code ShopifyCatalogActivationService.freshActivationKey()}): a re-used key never
     *                       re-activates an inactive level — Shopify answers "A previous request with this
     *                       idempotency key failed" even when that request succeeded (dev store, activation.py 1b).
     * @throws ShopifyException on any other userError
     */
    void activateInventoryItem(String shopDomain, String token, String inventoryItemGid,
                                String locationGid, String idempotencyKey);

    /**
     * Part D P2 (2026-11-08) — the inactive-level guard's read: of these items, the ones whose inventory level at
     * {@code locationGid} is NOT active — inactive, never created, or the item itself gone. One read per chunk of at
     * most {@link #MAX_INPUT_ARRAY} ids ({@code nodes(ids:)} → {@code inventoryLevel(locationId:)}, which answers null
     * for an inactive level — dev store 2026-11-08). Read-only, no mutation.
     *
     * <p>Every write path at the Traced Main location that has no read of its own calls this right before it sends:
     * a decrement / move / batch push sends nothing for an item in the result (skip {@code main_level_inactive},
     * CRITICAL alert); an increment re-activates with a fresh key and checks again (MainLevelGuardContractTest).
     *
     * @throws ShopifyException when the read fails — nothing was sent; the caller treats it as a definite,
     *                          retryable "not sent"
     */
    java.util.Set<String> inactiveMainLevels(String shopDomain, String token, String locationGid,
                                             java.util.Collection<String> inventoryItemGids);

    /** Part D P3 audit: at most this many items per {@link #auditMainLevels} request (~600 cost points). */
    int MAIN_LEVEL_AUDIT_BATCH = 10;

    /**
     * Part D P3 (2026-11-08) — one item's level at the Traced Main location as the READ-ONLY audit sees it.
     * {@code state}: active | inactive | missing (no level there; the item's level list is complete) | unknown (Main
     * not among the first 20 levels and more exist — nothing guessed) | item_gone (Shopify returned no node).
     * available / onHand: the level's quantities when there is a level (an inactive level's = HIDDEN stock), else null.
     */
    record MainLevelAudit(String inventoryItemGid, String sku, String state, Integer available, Integer onHand) {}

    /**
     * Part D P3 — READ-ONLY: every level of these items INCLUDING inactive ones ({@code inventoryLevels(first: 20,
     * includeInactive: true)}), classified at {@code locationGid}. One request for at most
     * {@link #MAIN_LEVEL_AUDIT_BATCH} items (more → IllegalArgumentException); the transport waits until 400 cost
     * points are back before sending. Used only by MainLevelAuditJob. A failed read throws ShopifyException.
     */
    List<MainLevelAudit> auditMainLevels(String shopDomain, String token, String locationGid, List<String> inventoryItemGids);

    /**
     * Batch form of {@link #resolveInventoryItemId}: one nodes(ids:) read per chunk of at most
     * {@link #MAX_INPUT_ARRAY} variant GIDs (Shopify caps every input array at 250 —
     * https://shopify.dev/docs/api/usage/limits, "Input limits"). Returns variantGid →
     * inventoryItem GID for the variants Shopify returned with an inventoryItem; a variant
     * that is missing (deleted, wrong store) is simply absent from the map.
     */
    Map<String, String> resolveInventoryItemIds(String shopDomain, String token, List<String> variantGids);

    /**
     * Deleted variants, Part B (2026-12-10): which of these variant GIDs Shopify no longer has — {@code nodes(ids:)}
     * answered null for them. READ ONLY, one read per chunk of at most {@link #MAX_INPUT_ARRAY} ids. A failed read
     * throws (the caller marks nothing); a node returned in any shape counts as present. The ONE caller is
     * catalog.VariantDeletion — the only evidence a variant is deleted.
     */
    default java.util.Set<String> missingVariantNodes(String shopDomain, String token, List<String> variantGids) {
        throw new UnsupportedOperationException("missingVariantNodes");
    }

    /** One inventoryActivate to send: the item and its own @idempotent key. */
    record ActivationRequest(String inventoryItemGid, String idempotencyKey) {}

    /** The outcome for one item: error == null means active (or already active) at the location. */
    record ActivationResult(String inventoryItemGid, String error) {
        public boolean ok() { return error == null; }
    }

    /**
     * Batch form of {@link #activateInventoryItem}: {@link #ACTIVATION_BATCH_SIZE} aliased
     * inventoryActivate mutations per request, at most {@link #ACTIVATION_CONCURRENCY} requests in
     * flight, each through the throttle-aware transport. Every alias carries only inventoryItemId +
     * locationId (never a quantity) and its own @idempotent key. One alias's error never fails the
     * others: the result has one entry per request, in order, with that item's error (or null).
     * "Already active" counts as success, same as the single form.
     */
    List<ActivationResult> activateInventoryItems(String shopDomain, String token, String locationGid,
                                                  List<ActivationRequest> requests);

    /**
     * Failed-increment recovery (Part D) — the RECOVERY CHECK: an identical re-send of an adjust whose
     * first attempt was ambiguous — same positive delta, same idempotency key, the SAME changeFromQuantity
     * that was sent the first time (no fresh read). Positive delta only, validated before any network call;
     * exactly one HTTP attempt.
     *
     * <p>It does NOT reliably replay the first result. Shopify checks changeFromQuantity BEFORE it looks up
     * the idempotency key (Move S0, 2026-11-07): if the first send LANDED, the quantity has moved and the
     * re-send answers CHANGE_FROM_QUANTITY_STALE; a key Shopify no longer holds is processed as new. Only a
     * success means "applied once". Any answer that isn't a success therefore stays AMBIGUOUS — never
     * REJECTED, never NEVER_SENT — and a userError / non-THROTTLED top-level error / no data sets
     * {@link ShopifyAdjustFailedException#probeStale()}: the claim is not sent again automatically and a
     * person checks Shopify.
     */
    void resendInventoryAdjustment(String shopDomain, String token, String inventoryItemGid,
                                   String locationGid, int positiveDelta, String reason,
                                   String idempotencyKey, Integer changeFromQuantity);

    int MAX_INPUT_ARRAY = 250;
    int ACTIVATION_BATCH_SIZE = 25;
    int ACTIVATION_CONCURRENCY = 2;

    /**
     * Adjusts on_hand at a location by a POSITIVE delta only, via inventoryAdjustQuantities.
     * This is the ONLY quantity-increasing write shape in FR-17 v2 — inventorySetOnHandQuantities
     * is forbidden everywhere (it can decrement) and must never be called.
     *
     * @param positiveDelta must be > 0
     * @param reason        Shopify inventory adjustment reason (e.g. "received", "restock")
     * @param idempotencyKey the mutation-level @idempotent key (mandatory as of API 2026-04) —
     *                       see {@link #idempotencyKey}. Must be STABLE across retries of the
     *                       same logical operation (Shopify dedupes server-side on this key).
     * @throws IllegalArgumentException if positiveDelta <= 0 — checked BEFORE any network call
     * @throws ShopifyException         on Shopify userErrors
     */
    void adjustInventoryQuantities(String shopDomain, String token, String inventoryItemGid,
                                    String locationGid, int positiveDelta, String reason,
                                    String idempotencyKey);

    /**
     * Moves quantity units from the "available" state to "damaged" at a location, via
     * inventoryMoveQuantities. on_hand is unchanged — the unit leaves the sellable pool.
     * Location stays fixed (from and to are the same locationGid); only the state name changes.
     *
     * Exactly one HTTP attempt (2026-10-10, D7) — classified like {@link #pushTransferOut}: HTTP 4xx,
     * userErrors (insufficient-available included) and THROTTLED-only-with-no-data are definite
     * ({@link ShopifyException}); a 5xx, a timeout / connection error, any other top-level GraphQL
     * error or an unreadable / empty body is {@link ShopifyAmbiguousException}.
     *
     * @param quantity must be > 0
     * @param referenceDocumentUri traced://piece/{piece_id} — Shopify requires it on inventoryMoveQuantities
     *                       (a null one was rejected in production, 2026-10-10); also sent as the
     *                       ledgerDocumentUri of the "damaged" terminal, which Shopify requires too
     * @return the inventoryMoveQuantities payload (stored on the claim as shopify_response)
     * @param idempotencyKey the mutation-level @idempotent key (mandatory as of API 2026-04) —
     *                       see {@link #idempotencyKey}. Must be STABLE across retries of the
     *                       same logical operation (Shopify dedupes server-side on this key).
     * @throws IllegalArgumentException if quantity <= 0 — checked BEFORE any network call
     * @throws ShopifyException         definite: nothing was applied (never retry-forced by the caller)
     * @throws ShopifyAmbiguousException no confirmed response — the caller must never re-send it
     */
    JsonNode moveAvailableToDamaged(String shopDomain, String token, String inventoryItemGid,
                                 String locationGid, int quantity, String reason,
                                 String referenceDocumentUri, String idempotencyKey);

    /**
     * Piece sync (2026-10-10, D7) — +1 for ONE piece coming back to good (hold_exit, and since D5/D11
     * piece_write_off_return / damaged_restore_increment). inventoryAdjustQuantities with a POSITIVE
     * delta — the FR-17 v2 increment shape, not a decrement — sent in exactly one HTTP attempt and
     * classified like {@link #pushTransferOut} (definite {@link ShopifyException} / ambiguous
     * {@link ShopifyAmbiguousException}), so an unconfirmed +1 is never sent twice.
     *
     * @param positiveDelta        must be > 0 — checked BEFORE any network call
     * @param referenceDocumentUri traced://piece/{piece_id}
     */
    void pushPieceIncrement(String shopDomain, String token, String inventoryItemGid,
                            String locationGid, int positiveDelta, String reason,
                            String referenceDocumentUri, String idempotencyKey);

    /** One variant's inventoryItem GID paired with its negative write-off delta. */
    record InventoryDelta(String inventoryItemGid, int negativeDelta) {}

    /**
     * FR-21 Step 5 — the SOLE sanctioned decrement path. Pushes ALL per-variant negative
     * deltas for one finalized stock-take session in a SINGLE inventoryAdjustQuantities
     * mutation (one changes list, one location, one call, one outcome) — never per-variant
     * calls, never inventorySetOnHandQuantities. A dedicated call site, deliberately NOT
     * routed through {@link #adjustInventoryQuantities} — that method's positive-only guard
     * is the FR-17 v2 invariant and is never modified; this is a separate method entirely.
     *
     * Retry safety: a negative delta is NOT idempotent at the business level (-2 applied
     * twice = -4). Implementations MUST make exactly one HTTP attempt — no internal
     * throttle-wait loop, no connection-error auto-retry — so the caller
     * (StockTakeShopifyPushJob) can classify a single, unambiguous outcome and apply the
     * FR-21 retry rule itself: definitive rejection is safe to retry, a genuinely
     * unconfirmed response is not.
     *
     * @param deltas               one entry per variant; every negativeDelta must be < 0
     * @param locationGid          the tenant's single is_fulfillment / linked location — the
     *                             only locationId this call may ever target
     * @param referenceDocumentUri traced://stock-take/{session_id} — trace + manual-verify anchor
     * @param idempotencyKey       the mutation-level @idempotent key, STABLE across retries of
     *                             the same finalize (Shopify dedupes server-side on this key)
     * @throws IllegalArgumentException if deltas is empty or any delta is >= 0 — checked
     *                                   BEFORE any network call
     * @throws ShopifyException          definitive rejection — Shopify responded (4xx, 5xx
     *                                    with a body, THROTTLED, or a GraphQL userError).
     *                                    Nothing was applied; safe for the caller to retry.
     * @throws ShopifyAmbiguousException no confirmed response reached this process (timeout,
     *                                    connection reset) — genuinely unknown whether Shopify
     *                                    applied it. Caller must NOT auto-retry.
     */
    void pushStockTakeWriteOff(String shopDomain, String token, List<InventoryDelta> deltas,
                                String locationGid, String referenceDocumentUri, String idempotencyKey);

    /**
     * FR-13.x — one of the named set of sanctioned decrement methods (CLAUDE.md, FR-21 §7
     * extension, approved 2026-08-23). A single piece is voided as a receiving-overcount /
     * duplicate-entry correction — NOT a loss. Deliberately self-contained, same shape and
     * same rationale as {@link #pushStockTakeWriteOff}: does not call {@code executeGraphQL()}
     * (which silently retries on connection/read timeout — see that method's javadoc), makes
     * exactly one HTTP attempt, and distinguishes a definitive rejection from a genuinely
     * unconfirmed response so the caller never double-decrements on retry.
     *
     * @param negativeDelta        must be < 0 (always -1 for a single piece in this build)
     * @param referenceDocumentUri traced://piece/{piece_id} — trace + manual-verify anchor
     * @param idempotencyKey       the mutation-level @idempotent key — piece_id (void is
     *                             terminal; a piece can only be voided once, ever)
     * @throws IllegalArgumentException if negativeDelta >= 0 — checked BEFORE any network call
     * @throws ShopifyException         definitive rejection — nothing was applied; safe to retry
     * @throws ShopifyAmbiguousException no confirmed response reached this process — caller
     *                                    must NOT auto-retry
     */
    void pushVoidCorrection(String shopDomain, String token, String inventoryItemGid,
                             String locationGid, int negativeDelta, String referenceDocumentUri,
                             String idempotencyKey);

    /**
     * FR-13.x — one of the named set of sanctioned decrement methods (CLAUDE.md, FR-21 §7
     * extension, approved 2026-08-23). A currently-sellable piece enters {@code on_hold} —
     * QC/quarantine — and leaves the sellable pool. Same self-contained, single-HTTP-attempt
     * shape as {@link #pushVoidCorrection} / {@link #pushStockTakeWriteOff}; deliberately does
     * not share code with either (no general-purpose decrement helper — CLAUDE.md invariant).
     *
     * @param negativeDelta        must be < 0 (always -1 for a single piece in this build)
     * @param referenceDocumentUri traced://piece/{piece_id} — trace + manual-verify anchor
     * @param idempotencyKey       the mutation-level @idempotent key — piece_id + the hold
     *                             event id (NOT piece_id alone: a piece can be held, released,
     *                             and held again, so piece_id alone would collide across cycles)
     * @throws IllegalArgumentException if negativeDelta >= 0 — checked BEFORE any network call
     * @throws ShopifyException         definitive rejection — nothing was applied; safe to retry
     * @throws ShopifyAmbiguousException no confirmed response reached this process — caller
     *                                    must NOT auto-retry
     */
    void pushHoldEnter(String shopDomain, String token, String inventoryItemGid,
                        String locationGid, int negativeDelta, String referenceDocumentUri,
                        String idempotencyKey);

    /**
     * Step 5a — the FOURTH member of the named set of sanctioned decrement methods (CLAUDE.md,
     * FR-21 §7 extension, approved 2026-09-26). A replacement piece of an internal exchange
     * order ('internal:exchange:%' — an order that never exists in Shopify) first leaves Traced
     * custody with the courier: Shopify never saw that sale, so without this it stays one unit
     * too high. Same self-contained, single-HTTP-attempt shape as {@link #pushVoidCorrection} /
     * {@link #pushHoldEnter}; deliberately shares no code with them (no general-purpose
     * decrement helper — CLAUDE.md invariant).
     *
     * @param negativeDelta        must be < 0 (always -1: one replacement piece)
     * @param referenceDocumentUri traced://piece/{piece_id} — trace + manual-verify anchor
     * @param idempotencyKey       the mutation-level @idempotent key — deterministic from the
     *                             piece (a piece leaves custody for a given exchange only once)
     * @throws IllegalArgumentException if negativeDelta >= 0 — checked BEFORE any network call
     * @throws ShopifyException         definitive rejection — nothing was applied; safe to retry
     * @throws ShopifyAmbiguousException no confirmed response reached this process — caller
     *                                    must NOT auto-retry
     */
    void pushExchangeDispatch(String shopDomain, String token, String inventoryItemGid,
                               String locationGid, int negativeDelta, String referenceDocumentUri,
                               String idempotencyKey);

    /**
     * Issue 2 (2026-10-08) — the FIFTH member of the named set of sanctioned decrement methods
     * (CLAUDE.md, FR-21 §7 extension; approved by Marawan 2026-10-08). Pieces leave the main
     * warehouse on a transfer whose destination is in 'remove' mode: ALL the transfer's per-variant
     * negative deltas go in ONE inventoryAdjustQuantities mutation at the Traced Main Warehouse GID
     * (one changes list, one location, one call, one outcome). Same self-contained, single-HTTP-attempt
     * shape as {@link #pushStockTakeWriteOff}; deliberately shares no code with any other decrement
     * method (no general-purpose decrement helper — CLAUDE.md invariant).
     *
     * @param deltas               one entry per variant; every negativeDelta must be < 0
     * @param locationGid          the tenant's linked main warehouse (is_fulfillment) — the only
     *                             locationId this call may ever target
     * @param referenceDocumentUri traced://transfer/{transfer_id} — trace + manual-verify anchor
     * @param idempotencyKey       the mutation-level @idempotent key — deterministic from the transfer
     * @throws IllegalArgumentException if deltas is empty or any delta is >= 0 — checked BEFORE any
     *                                   network call
     * @throws ShopifyException          definitive rejection — nothing was applied
     * @throws ShopifyAmbiguousException no confirmed response reached this process — caller must NOT
     *                                    auto-retry
     */
    void pushTransferOut(String shopDomain, String token, List<InventoryDelta> deltas,
                         String locationGid, String referenceDocumentUri, String idempotencyKey);

    /**
     * Kashier S7b (2026-12-05, Q11) — the TENTH member of the named set of sanctioned decrement methods (CLAUDE.md,
     * FR-21 §7 extension; approved by Marawan 2026-12-05). Sellable pieces put aside by the plan keep step
     * ({@code plan_held}) leave Shopify's "available" at the Traced Main Warehouse: ALL of one keep run's per-variant
     * negative deltas in ONE inventoryAdjustQuantities mutation (@idempotent) at that location only. Same self-contained,
     * single-HTTP-attempt shape and classification as {@link #pushTransferOut}; deliberately shares no code with any
     * other decrement method. One caller: PlanHoldShopifySync.pushNow.
     *
     * @param deltas               one entry per variant; every negativeDelta must be < 0
     * @param locationGid          the tenant's linked main warehouse — the only locationId this call may ever target
     * @param referenceDocumentUri traced://plan-hold/{keep_run_id}
     * @param idempotencyKey       deterministic from the keep run
     * @throws IllegalArgumentException if deltas is empty or any delta is >= 0 — checked BEFORE any network call
     * @throws ShopifyException          definite rejection — nothing was applied
     * @throws ShopifyAmbiguousException no confirmed response — the caller must NOT auto-retry
     */
    void pushPlanHold(String shopDomain, String token, List<InventoryDelta> deltas,
                      String locationGid, String referenceDocumentUri, String idempotencyKey);

    /**
     * Lookup adjustments (2026-10-10, D1) — the SIXTH member of the named set of sanctioned decrement
     * methods (CLAUDE.md, FR-21 §7 extension; approved by Marawan 2026-10-10). A piece Shopify counts
     * at the Traced Main Warehouse is adjusted available → lost or available → destroyed in Lookup:
     * −1 there, once. Same self-contained, single-HTTP-attempt shape as {@link #pushTransferOut} and
     * classified the same way; deliberately shares no code with any other decrement method (no
     * general-purpose decrement helper — CLAUDE.md invariant).
     *
     * @param negativeDelta        must be < 0 (always -1: one piece)
     * @param referenceDocumentUri traced://piece/{piece_id}
     * @param idempotencyKey       deterministic from the claim (piece + write-off event)
     * @throws IllegalArgumentException if negativeDelta >= 0 — checked BEFORE any network call
     * @throws ShopifyException          definite rejection — nothing was applied
     * @throws ShopifyAmbiguousException no confirmed response — the caller must NOT auto-retry
     */
    void pushPieceWriteOff(String shopDomain, String token, String inventoryItemGid,
                           String locationGid, int negativeDelta, String referenceDocumentUri,
                           String idempotencyKey);

    /**
     * Lookup "Sold" (C1, 2026-10-25) — the SEVENTH member of the named set of sanctioned decrement
     * methods (CLAUDE.md, FR-21 §7 extension). A piece Shopify counts at the Traced Main Warehouse is
     * marked sold outside Shopify in Lookup (available → sold): −1 there, once, reason "correction".
     * Same self-contained, single-HTTP-attempt shape as {@link #pushPieceWriteOff} and classified the
     * same way; deliberately shares no code with any other decrement method (no general-purpose
     * decrement helper — CLAUDE.md invariant). One caller: ShopifyInventoryService.pushPieceClaimNow.
     *
     * @param negativeDelta        must be < 0 (always -1: one piece)
     * @param referenceDocumentUri traced://piece/{piece_id}
     * @param idempotencyKey       deterministic from the claim (piece + sold event)
     * @throws IllegalArgumentException if negativeDelta >= 0 — checked BEFORE any network call
     * @throws ShopifyException          definite rejection — nothing was applied
     * @throws ShopifyAmbiguousException no confirmed response — the caller must NOT auto-retry
     */
    void pushPieceSold(String shopDomain, String token, String inventoryItemGid,
                       String locationGid, int negativeDelta, String referenceDocumentUri,
                       String idempotencyKey);

    /**
     * Back to good (2026-10-10, D11) — the reverse of {@link #moveAvailableToDamaged}: ONE unit moves
     * damaged → available at the same location (inventoryMoveQuantities; on_hand unchanged). A move,
     * not a decrement — never part of the named decrement set. Single attempt, classified like
     * {@link #pushTransferOut}.
     *
     * @param quantity must be > 0 — checked BEFORE any network call
     * @param referenceDocumentUri traced://piece/{piece_id}
     */
    JsonNode moveDamagedToAvailable(String shopDomain, String token, String inventoryItemGid,
                                String locationGid, int quantity, String reason,
                                String referenceDocumentUri, String idempotencyKey);

    /** One inventoryItem's current "available" quantity at a location (Part C reconcile read). */
    record InventoryLevel(String inventoryItemGid, int available) {}

    /**
     * Reads current "available" quantities for a batch of inventory items at a single
     * location. Used only for the Part C reconcile report/guard — never for a write decision
     * that would decrement (FR-17 v2 forbids that regardless of what this read shows).
     * An item with no InventoryLevel at the location yet (never activated) is reported as 0.
     */
    List<InventoryLevel> fetchAvailableQuantities(String shopDomain, String token,
                                                    String locationGid, List<String> inventoryItemGids);

    /**
     * Main reconcile (V201, R1 — READ ONLY): one inventory item's quantities at the Traced Main location.
     * {@code stocked} = false when the item has no InventoryLevel there (never activated): every quantity is then 0.
     */
    record MainLevel(String inventoryItemGid, boolean stocked, int onHand, int available, int committed, int damaged) {}

    /** One page of every level at a location, for the full sweep; {@code nextCursor} null on the last page. */
    record MainLevelsPage(List<MainLevel> levels, String nextCursor) {}

    /**
     * Main reconcile per-variant read: on_hand / available / committed / damaged of these items at one location
     * (nodes(ids:), ≤ 250 ids per call). Read-only — the reconciler compares ON-HAND (available excludes committed).
     */
    List<MainLevel> fetchMainLevels(String shopDomain, String token, String locationGid, List<String> inventoryItemGids);

    /**
     * Main reconcile sweep read: one page (250) of location(id).inventoryLevels with the same four quantities.
     * Read-only. Its own read, separate from the analytics stock read (that one is analytics-only by guard).
     */
    MainLevelsPage fetchMainLevelsPage(String shopDomain, String token, String locationGid, String afterCursor);

    /**
     * Main reconcile (V203, R2, approved 2026-11-04) — named write (8) of the FR-17 v2 amendment: Part 1. A Shopify
     * fulfillment line Shopify fulfilled from ANOTHER location whose pieces Traced shipped: −N at the Traced Main
     * location, exactly once per (fulfillment id, line item id) — the claim row is the guard. One caller
     * (MainReconcileWriter). Self-contained, single HTTP attempt, classified like {@link #pushPieceWriteOff}; shares no
     * code with any other decrement method.
     *
     * @param negativeDelta must be < 0 — checked BEFORE any network call
     * @throws ShopifyException          definite rejection — nothing was applied
     * @throws ShopifyAmbiguousException no confirmed response — the caller must NOT auto-retry
     */
    void pushPart1MainDecrement(String shopDomain, String token, String inventoryItemGid, String locationGid,
                                int negativeDelta, String referenceDocumentUri, String idempotencyKey);

    /**
     * Main reconcile (V203, R2, approved 2026-11-04) — named write (9) of the FR-17 v2 amendment: one confirmed
     * difference at the Traced Main location, ±delta via inventoryAdjustQuantities on "available" (Shopify adjusts
     * on_hand only through a named quantity; available moves on_hand by the same delta) with changeFromQuantity = the
     * "available" Traced read immediately before (compare-and-set). One caller (MainReconcileWriter). Single HTTP
     * attempt, classified like {@link #pushPieceWriteOff}.
     *
     * @param delta              ≠ 0 — checked BEFORE any network call
     * @param changeFromQuantity required (never null — no opting out of the compare-and-set)
     * @throws ShopifyCasStaleException  the quantity changed since the read — definite, nothing applied
     * @throws ShopifyException          other definite rejection — nothing was applied
     * @throws ShopifyAmbiguousException no confirmed response — the caller must NOT auto-retry
     */
    void pushMainReconcile(String shopDomain, String token, String inventoryItemGid, String locationGid, int delta,
                           Integer changeFromQuantity, String referenceDocumentUri, String idempotencyKey);

    // ---- scope utilities -----------------------------------------------

    /**
     * Returns true if the comma-separated grantedScopeCsv satisfies the required scope.
     *
     * Shopify's implied-scope rule: write_X is issued alone and implicitly covers read_X.
     * Shopify never echoes the redundant read_X in the access_scopes response. A plain
     * containsAll check therefore treats write_inventory as NOT satisfying read_inventory,
     * making the check permanently fail once write_inventory is in the scope list.
     *
     * Rule: required is satisfied if granted contains it directly, OR if required starts
     * with "read_" and granted contains the corresponding "write_" variant.
     */
    // Exposes the internal GraphQL transport for ShopifyLocationGatewayImpl.
    // Strips the outer "data" envelope — callers must NOT path into ".data" on the result.
    JsonNode executeGraphQLPublic(String shopDomain, String token, String query, JsonNode variables);

    /**
     * Shopify-native returns S1 (read-only): the WHOLE GraphQL response (data + errors) — throttle / HTTP handling as
     * every other call — so the caller can tell ACCESS_DENIED (a scope the store hasn't approved yet) from any other
     * error. Used only by ShopifyReturnsGatewayImpl.
     */
    default JsonNode executeGraphQLResponsePublic(String shopDomain, String token, String query, JsonNode variables) {
        throw new UnsupportedOperationException("executeGraphQLResponsePublic");
    }

    /**
     * Shopify-native returns S5a — exactly ONE HTTP attempt of a returns WRITE mutation (no Resilience4j retry, no
     * throttle sleep-and-resend: a re-sent returnCreate would create a second return), classified into
     * {@link ReturnsWriteResponse}. {@code field} is the mutation's root field (its payload is returned). Called ONLY
     * by ShopifyReturnsWriteGatewayImpl (ShopifyReturnsWriteGuardTest).
     */
    default ReturnsWriteResponse executeReturnsWriteOnce(String shopDomain, String token, String mutation,
                                                         JsonNode variables, String field) {
        throw new UnsupportedOperationException("executeReturnsWriteOnce");
    }

    static boolean isScopeGranted(String required, String grantedScopeCsv) {
        if (grantedScopeCsv == null || grantedScopeCsv.isBlank()) return false;
        for (String s : grantedScopeCsv.split(",")) {
            if (required.equals(s.strip())) return true;
        }
        if (required.startsWith("read_")) {
            String writeVariant = "write_" + required.substring(5);
            for (String s : grantedScopeCsv.split(",")) {
                if (writeVariant.equals(s.strip())) return true;
            }
        }
        return false;
    }

    /**
     * Builds the "Token lacks X scope" error message, phrased for how the store must actually
     * fix it — which differs by connection_type. OAuth stores fix a missing scope by
     * reconnecting through the consent screen (Shopify re-prompts for the updated scope list).
     * custom_app_cc stores have no consent screen: their scopes are configured directly on the
     * Dev Dashboard custom app (Settings > Apps > Develop apps > [app] > Configuration), and a
     * fresh client-credentials exchange picks up whatever is currently configured there — saying
     * "reconnect" for CC is actively wrong and sends the merchant down the wrong fix.
     */
    static String scopeGrantMessage(String connectionType, String scopeName, String grantedScopesCsv) {
        String granted = grantedScopesCsv != null ? grantedScopesCsv : "none";
        String howToFix = "custom_app_cc".equals(connectionType)
            ? "update the custom app's Admin API access scopes in the store admin " +
              "(Settings > Apps > Develop apps) and reissue the token"
            : "store must reconnect to grant the current scope list";
        return "Token lacks " + scopeName + " scope (granted: " + granted + ") — " + howToFix;
    }

    /**
     * Derives a STABLE @idempotent key (mandatory as of API 2026-04 on inventoryAdjustQuantities,
     * inventoryMoveQuantities, inventoryActivate, locationDeactivate — see the changelog "Making
     * idempotency mandatory for inventory adjustments and refund mutations") from the same
     * logical-operation tuple as the DB claim row in ShopifyInventoryService/
     * ShopifyInventoryReconcileService: (tenantId, triggerType, triggerId, variantId, locationId).
     *
     * Deterministic, not random: UUID.nameUUIDFromBytes produces the SAME UUID for the SAME
     * input every time (a name-based/v3 UUID, not a random v4) — a retry of the exact same
     * operation (same trigger row) reuses the same key, so Shopify's own idempotency dedupe and
     * our DB claim-row agree on what counts as "the same operation." A genuinely different
     * operation (different trigger_id, variant, or location) produces a different key. The
     * result is formatted as a UUID string, satisfying Shopify's collision-avoidance guidance,
     * without needing per-call randomness or a stored key column.
     */
    static String idempotencyKey(Object tenantId, String triggerType, String triggerId,
                                  Object variantId, Object locationId) {
        String joined = tenantId + "|" + triggerType + "|" + triggerId + "|" + variantId + "|" + locationId;
        return UUID.nameUUIDFromBytes(joined.getBytes(StandardCharsets.UTF_8)).toString();
    }
}
