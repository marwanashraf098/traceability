package com.traceability.integrations.shopify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Shopify Admin API client backed by Spring RestClient.
 *
 * Retry strategy (two separate mechanisms):
 *   - Transient HTTP failures (connection error, 5xx): Resilience4j Retry,
 *     3 attempts, 1-second wait between each.
 *   - THROTTLED GraphQL response: manual sleep computed from Shopify's
 *     throttleStatus (dynamic wait = (requestedCost - currentlyAvailable) / restoreRate).
 *     After sleeping, the request is re-issued (up to MAX_THROTTLE_RETRIES times).
 *     Using Resilience4j for throttle would add a fixed extra wait on top of our
 *     computed sleep, doubling the delay — so we handle it separately.
 *
 * API version is pinned from config (shopify.api-version). No "latest" anywhere.
 */
@Service
class ShopifyHttpGateway implements ShopifyGateway {

    private static final Logger log = LoggerFactory.getLogger(ShopifyHttpGateway.class);

    private static final int MAX_THROTTLE_RETRIES = 5;
    // inventoryActivate: 10 (mutation) + 1 (inventoryLevel) requested points per alias.
    private static final int ACTIVATION_COST_PER_ALIAS = 11;
    private static final int ACTIVATION_THROTTLE_ATTEMPTS = 3;
    private static final int THROTTLE_MIN_WAIT_MS = 500;

    // No status filter: every product status is imported (ACTIVE, DRAFT, ARCHIVED, and
    // UNLISTED, which 2026-04 returns as its own value). The status is stored lowercase and
    // only the portal's exchange option reads it (ExchangeOptions / PortalService).
    private static final String PRODUCTS_QUERY = """
            query ProductsPage($cursor: String) {
              products(first: 50, after: $cursor) {
                pageInfo { hasNextPage endCursor }
                edges {
                  node {
                    id title status
                    featuredImage { url }
                    variants(first: 50) {
                      pageInfo { hasNextPage endCursor }
                      edges {
                        node { id sku title price inventoryItem { id } }
                      }
                    }
                  }
                }
              }
            }
            """;

    // Follow-up for a product whose first 50 variants didn't cover all of them — fetched per
    // product through the same throttle-aware executeGraphQL until its variants are exhausted.
    private static final String PRODUCT_VARIANTS_QUERY = """
            query ProductVariantsPage($id: ID!, $cursor: String) {
              product(id: $id) {
                variants(first: 250, after: $cursor) {
                  pageInfo { hasNextPage endCursor }
                  edges {
                    node { id sku title price inventoryItem { id } }
                  }
                }
              }
            }
            """;

    // Build B: how much customer PII the orders import asks for, per store (see orderPiiTier).
    //   FULL      shipping + billing address blocks AND customer { firstName lastName defaultPhoneNumber }
    //             — customer needs read_customers;
    //   ADDRESSES shipping + billing only (read_orders + approved protected customer data);
    //   NONE      no PII fields at all — the pre-Build-B query.
    // The precedence itself (shipping → customer → billing) is SQL: shopify_order_pii_* (V144). Email is
    // never requested. Validated against the 2026-04 Admin schema (Customer.phone is deprecated — hence
    // defaultPhoneNumber).
    enum OrderPiiTier { FULL, ADDRESSES, NONE;
        OrderPiiTier lower() { return this == FULL ? ADDRESSES : NONE; }
    }

    static String ordersQuery(OrderPiiTier tier) {
        return ordersQuery(tier, true);
    }

    /**
     * Portal fees F0: each line's unit price after every discount (stored as 'paid_unit_price', read through
     * V208's order_line_paid_unit_price). {@code withPrices=false} is the pre-F0 query — used only when Shopify
     * refuses the priced one as too expensive (MAX_COST_EXCEEDED), so the field can never fail an import.
     */
    static final String LINE_PAID_PRICE_FIELD = "discountedUnitPriceAfterAllDiscountsSet { shopMoney { amount } }";

    static String ordersQuery(OrderPiiTier tier, boolean withPrices) {
        String pii = switch (tier) {
            case FULL -> """
                    shippingAddress { name phone address1 address2 city province zip country }
                    billingAddress { name phone }
                    customer { id firstName lastName defaultPhoneNumber { phoneNumber } }
                    """;
            case ADDRESSES -> """
                    shippingAddress { name phone address1 address2 city province zip country }
                    billingAddress { name phone }
                    """;
            case NONE -> "";
        };
        return """
            query OrdersPage($cursor: String, $queryStr: String) {
              orders(first: 50, after: $cursor, query: $queryStr, sortKey: CREATED_AT) {
                pageInfo { hasNextPage endCursor }
                edges {
                  node {
                    id name createdAt updatedAt
                    lineItems(first: 100) {
                      edges {
                        node {
                          id quantity currentQuantity
                          variant { id }
            """ + (withPrices ? "              " + LINE_PAID_PRICE_FIELD + "\n" : "") + """
                        }
                      }
                    }
                    currentTotalPriceSet { shopMoney { amount } }
                    displayFinancialStatus displayFulfillmentStatus
                    paymentGatewayNames tags
            """ + pii + """
                  }
                }
              }
            }
            """;
    }

    private static final String ACCESS_SCOPES_QUERY =
            "query AppAccessScopes { currentAppInstallation { accessScopes { handle } } }";

    static final Duration PII_TIER_TTL = Duration.ofHours(1);
    static final Duration PII_TIER_TTL_UNKNOWN = Duration.ofMinutes(5);

    private record CachedTier(OrderPiiTier tier, Instant until) {}

    /** Per shop domain — the token's scopes rarely change; a reconnect is picked up within the TTL. */
    private final java.util.concurrent.ConcurrentHashMap<String, CachedTier> orderPiiTiers =
            new java.util.concurrent.ConcurrentHashMap<>();

    private final RestClient restClient;
    // Separate client for token exchange / refresh — bounded 10 s read timeout so a Shopify
    // hang doesn't hold a Hikari connection (and the SELECT FOR UPDATE row lock) indefinitely.
    // Hikari pool = 5; pilot stores ≤ 3 → at most 3 connections held ≤ 10 s each during
    // simultaneous refresh, leaving 2 connections free for other operations.
    private final RestClient tokenRestClient;
    private final ObjectMapper mapper;
    private final String apiVersion;
    private final String clientId;
    private final String clientSecret;
    private final Retry retry;

    /**
     * Spring's constructor (2026-11-05): explicit HTTP timeouts on the main Admin API client — connect
     * {@code shopify.http.connect-timeout} (5 s), read {@code shopify.http.read-timeout} (30 s). Before, the
     * builder's default factory had NO read timeout: a Shopify call that never answered held its JobRunr worker
     * (and any DB connection / row lock its caller held) forever. Same factory type Spring Boot picks by default
     * (ClientHttpRequestFactories), only the timeouts added. A timeout is a ResourceAccessException: retried by
     * the read path's Resilience4j retry (≤ 3 × (connect + read) + 2 s), and classified ambiguous — never
     * re-sent — by the single-attempt named writes, exactly like any other no-answer.
     */
    @org.springframework.beans.factory.annotation.Autowired
    ShopifyHttpGateway(
            RestClient.Builder builder,
            ObjectMapper mapper,
            @Value("${shopify.api-version}") String apiVersion,
            @Value("${shopify.client-id}") String clientId,
            @Value("${shopify.client-secret}") String clientSecret,
            @Value("${shopify.http.connect-timeout:5s}") Duration connectTimeout,
            @Value("${shopify.http.read-timeout:30s}") Duration readTimeout) {
        this(builder.requestFactory(timeoutFactory(connectTimeout, readTimeout)), null, mapper, apiVersion,
             clientId, clientSecret);
    }

    /** Hand-wired (tests): the builder as given (e.g. with an interceptor), no extra timeouts. */
    ShopifyHttpGateway(RestClient.Builder builder, ObjectMapper mapper, String apiVersion,
                       String clientId, String clientSecret) {
        this(builder, null, mapper, apiVersion, clientId, clientSecret);
    }

    static org.springframework.http.client.ClientHttpRequestFactory timeoutFactory(Duration connect, Duration read) {
        return org.springframework.boot.web.client.ClientHttpRequestFactories.get(
            org.springframework.boot.web.client.ClientHttpRequestFactorySettings.DEFAULTS
                .withConnectTimeout(connect).withReadTimeout(read));
    }

    /**
     * Test seam: {@code tokenBuilder} replaces the token endpoint's client (null = the production one,
     * 5 s connect / 10 s read) so a test can see the exact /admin/oauth/access_token request.
     */
    ShopifyHttpGateway(RestClient.Builder builder, RestClient.Builder tokenBuilder, ObjectMapper mapper,
                       String apiVersion, String clientId, String clientSecret) {
        this.restClient   = builder.build();
        this.mapper       = mapper;
        this.apiVersion   = apiVersion;
        this.clientId     = clientId;
        this.clientSecret = clientSecret;
        this.retry = Retry.of("shopify-http", RetryConfig.custom()
                .maxAttempts(3)
                .waitDuration(Duration.ofSeconds(1))
                .retryExceptions(ResourceAccessException.class)
                .ignoreExceptions(ShopifyException.class)
                .build());

        SimpleClientHttpRequestFactory tokenFactory = new SimpleClientHttpRequestFactory();
        tokenFactory.setConnectTimeout(Duration.ofSeconds(5));
        tokenFactory.setReadTimeout(Duration.ofSeconds(10));
        this.tokenRestClient = tokenBuilder != null
            ? tokenBuilder.build()
            : RestClient.builder().requestFactory(tokenFactory).build();
    }

    // ---- public API -----------------------------------------------------

    // App Store review 2.2.4 (GraphQL Admin API, not REST) — these two previously called
    // REST GET /admin/api/{v}/shop.json. Replaced with the equivalent `shop { ... }` GraphQL
    // query, each requesting only the fields it actually consumes. Routed through the shared
    // executeGraphQL() helper (retry + throttle handling), the same machinery every other
    // read in this class already uses — not a new HTTP path.
    private static final String SHOP_NAME_QUERY = """
            query ValidateShop {
              shop { name }
            }
            """;

    private static final String SHOP_INFO_QUERY = """
            query FetchShop {
              shop { name email ianaTimezone }
            }
            """;

    @Override
    public String validateShop(String shopDomain, String token) {
        JsonNode data = executeGraphQL(shopDomain, token, SHOP_NAME_QUERY, mapper.createObjectNode());
        JsonNode shop = data.path("shop");
        if (shop.isMissingNode() || shop.isNull()) {
            throw new ShopifyException("Shopify shop query returned no shop");
        }
        return shop.path("name").asText("unknown");
    }

    @Override
    public ShopInfo fetchShop(String shopDomain, String token) {
        JsonNode data = executeGraphQL(shopDomain, token, SHOP_INFO_QUERY, mapper.createObjectNode());
        JsonNode shop = data.path("shop");
        if (shop.isMissingNode() || shop.isNull()) {
            throw new ShopifyException("Shopify shop query returned no shop for fetchShop");
        }
        return new ShopInfo(
            nullableText(shop, "email"),
            shop.path("name").asText(""),
            shop.path("ianaTimezone").asText("UTC"));
    }

    @Override
    public TokenResponse exchangeCode(String shopDomain, String code) {
        String url = "https://" + shopDomain + "/admin/oauth/access_token";
        JsonNode resp = Retry.decorateSupplier(retry, () ->
            tokenRestClient.post()
                .uri(url)
                .header("Content-Type", "application/json")
                .body(Map.of(
                    "client_id",     clientId,
                    "client_secret", clientSecret,
                    "code",          code,
                    "expiring",      "1"))
                .retrieve()
                .body(JsonNode.class)
        ).get();
        if (resp == null || !resp.has("access_token")) {
            throw new ShopifyException("Token exchange response missing access_token from " + shopDomain);
        }
        return expiringOfflineToken(shopDomain, resp);
    }

    /**
     * Parses an expiring offline token response (OAuth code exchange and session-token exchange,
     * both sent with expiring=1). No defaults: a missing refresh token or expiry means Shopify issued
     * a NON-expiring token, which the Admin API rejects — refused here, before any caller can store it.
     */
    private static TokenResponse expiringOfflineToken(String shopDomain, JsonNode resp) {
        TokenResponse t = new TokenResponse(
            resp.get("access_token").asText(),
            resp.hasNonNull("refresh_token") ? resp.get("refresh_token").asText() : null,
            resp.path("expires_in").asLong(0),
            resp.path("refresh_token_expires_in").asLong(0),
            resp.path("scope").asText(null));
        ShopifyStoredToken.requireExpiring(shopDomain, t);
        return t;
    }

    @Override
    public TokenResponse refreshAccessToken(String shopDomain, String refreshToken) {
        String url = "https://" + shopDomain + "/admin/oauth/access_token";
        try {
            JsonNode resp = tokenRestClient.post()
                .uri(url)
                .header("Content-Type", "application/json")
                .body(Map.of(
                    "client_id",     clientId,
                    "client_secret", clientSecret,
                    "grant_type",    "refresh_token",
                    "refresh_token", refreshToken))
                .retrieve()
                .body(JsonNode.class);
            if (resp == null || !resp.has("access_token") || !resp.has("refresh_token")) {
                throw new ShopifyException("Refresh response missing required fields from " + shopDomain);
            }
            return new TokenResponse(
                resp.get("access_token").asText(),
                resp.get("refresh_token").asText(),
                resp.path("expires_in").asLong(3600),
                resp.path("refresh_token_expires_in").asLong(7776000),
                resp.path("scope").asText(null));
        } catch (HttpClientErrorException e) {
            // 4xx — refresh token invalid, expired, or revoked
            log.warn("Shopify refresh rejected ({}): shop={}", e.getStatusCode(), shopDomain);
            throw new ShopifyStoreNeedsReauthException(shopDomain,
                "Shopify rejected refresh with " + e.getStatusCode());
        } catch (HttpServerErrorException e) {
            // 5xx — Shopify-side issue; refresh token still valid
            log.warn("Shopify refresh 5xx ({}): shop={}", e.getStatusCode(), shopDomain);
            throw new ShopifyTransientException(
                "Shopify refresh server error " + e.getStatusCode() + " for " + shopDomain, e);
        } catch (ResourceAccessException e) {
            // timeout or connection reset
            log.warn("Shopify refresh timeout/connection-reset: shop={}", shopDomain);
            throw new ShopifyTransientException(
                "Shopify refresh network failure for " + shopDomain, e);
        } catch (ShopifyStoreNeedsReauthException | ShopifyTransientException e) {
            throw e; // already classified above or from response-field check
        } catch (RestClientException e) {
            // any other HTTP anomaly — treat as transient
            log.warn("Shopify refresh unexpected error: shop={}", shopDomain, e);
            throw new ShopifyTransientException(
                "Shopify refresh unexpected failure for " + shopDomain, e);
        }
    }

    @Override
    public void revokeAccessToken(String shopDomain, String token) {
        String url = "https://" + shopDomain + "/admin/api_permissions/current.json";
        try {
            restClient.delete()
                .uri(url)
                .header("X-Shopify-Access-Token", token)
                .retrieve()
                .toBodilessEntity();
        } catch (HttpClientErrorException e) {
            throw new ShopifyException(
                "Token revoke HTTP " + e.getStatusCode().value() + " for " + shopDomain, e);
        } catch (HttpServerErrorException e) {
            throw new ShopifyException(
                "Token revoke HTTP " + e.getStatusCode().value() + " for " + shopDomain, e);
        } catch (ResourceAccessException e) {
            throw new ShopifyTransientException("Token revoke network failure for " + shopDomain, e);
        }
    }

    @Override
    public ProductPage fetchProductsPage(String shopDomain, String token, String cursor) {
        ObjectNode vars = mapper.createObjectNode();
        if (cursor != null) vars.put("cursor", cursor);
        JsonNode data = executeGraphQL(shopDomain, token, PRODUCTS_QUERY, vars);
        JsonNode conn = data.path("products");
        List<Product> products = new ArrayList<>();
        for (JsonNode edge : conn.path("edges")) {
            JsonNode node = edge.path("node");
            List<Variant> variants = parseVariants(node.path("variants"));
            JsonNode variantsPageInfo = node.path("variants").path("pageInfo");
            if (variantsPageInfo.path("hasNextPage").asBoolean(false)) {
                variants.addAll(fetchRemainingVariants(shopDomain, token, node.path("id").asText(),
                        variantsPageInfo.path("endCursor").asText(null)));
            }
            products.add(new Product(
                    node.path("id").asText(),
                    node.path("title").asText(""),
                    node.path("status").asText("active").toLowerCase(),
                    node.path("featuredImage").path("url").asText(null),
                    variants));
        }
        return new ProductPage(products, conn.path("pageInfo").path("hasNextPage").asBoolean(),
                conn.path("pageInfo").path("endCursor").asText(null));
    }

    private List<Variant> fetchRemainingVariants(String shopDomain, String token, String productGid, String cursor) {
        List<Variant> out = new ArrayList<>();
        while (cursor != null) {
            ObjectNode vars = mapper.createObjectNode().put("id", productGid).put("cursor", cursor);
            JsonNode conn = executeGraphQL(shopDomain, token, PRODUCT_VARIANTS_QUERY, vars)
                    .path("product").path("variants");
            out.addAll(parseVariants(conn));
            cursor = conn.path("pageInfo").path("hasNextPage").asBoolean(false)
                    ? conn.path("pageInfo").path("endCursor").asText(null) : null;
        }
        return out;
    }

    @Override
    public OrderPage fetchOrdersPage(String shopDomain, String token, String cursor, String createdAfter) {
        ObjectNode vars = mapper.createObjectNode();
        if (cursor != null) vars.put("cursor", cursor);
        vars.put("queryStr", "created_at:>" + createdAfter);
        OrderPiiTier tier = orderPiiTier(shopDomain, token);
        boolean withPrices = linePricesAllowed(shopDomain);
        JsonNode data;
        while (true) {
            JsonNode response = postGraphQL(shopDomain, token, ordersQuery(tier, withPrices), vars);
            if (withPrices && hasMaxCostExceeded(response)) {
                withPrices = noLinePrices(shopDomain, "orders import");
                continue;
            }
            if (tier != OrderPiiTier.NONE && hasAccessDenied(response)) {
                // A missing scope / unapproved field must never fail or empty the import: ask for less.
                OrderPiiTier lower = tier.lower();
                log.warn("Shopify orders import: ACCESS_DENIED for customer data at tier {} on {} — retrying at {}",
                         tier, shopDomain, lower);
                orderPiiTiers.put(shopDomain, new CachedTier(lower, Instant.now().plus(PII_TIER_TTL)));
                tier = lower;
                continue;
            }
            JsonNode errors = response.get("errors");
            if (errors != null && errors.isArray() && errors.size() > 0) {
                throw new ShopifyException("Shopify GraphQL error: " + errors.get(0).path("message").asText());
            }
            data = response.get("data");
            if (data == null) throw new ShopifyException("Shopify GraphQL response has no data field");
            break;
        }
        JsonNode conn = data.path("orders");
        return new OrderPage(parseOrders(conn), conn.path("pageInfo").path("hasNextPage").asBoolean(),
                conn.path("pageInfo").path("endCursor").asText(null));
    }

    // ---- P4c: the returns portal's on-demand lookup ------------------------------

    /** One order by name, with what the portal needs: lines, tracking numbers, the tier's customer fields. */
    static String portalOrderQuery(OrderPiiTier tier) {
        return portalOrderQuery(tier, true);
    }

    static String portalOrderQuery(OrderPiiTier tier, boolean withPrices) {
        String pii = switch (tier) {
            case FULL -> """
                    shippingAddress { name phone address1 address2 city province zip country }
                    billingAddress { name phone }
                    customer { id firstName lastName defaultPhoneNumber { phoneNumber } }
                    """;
            case ADDRESSES -> """
                    shippingAddress { name phone address1 address2 city province zip country }
                    billingAddress { name phone }
                    """;
            case NONE -> "";
        };
        return """
            query PortalOrder($queryStr: String) {
              orders(first: 2, query: $queryStr) {
                edges {
                  node {
                    id name createdAt updatedAt
                    lineItems(first: 100) {
                      edges { node { id quantity currentQuantity variant { id }
            """ + (withPrices ? "              " + LINE_PAID_PRICE_FIELD + "\n" : "") + """
                      } }
                    }
                    fulfillments(first: 20) { status trackingInfo(first: 5) { number company } }
                    currentTotalPriceSet { shopMoney { amount currencyCode } }
                    displayFinancialStatus paymentGatewayNames
            """ + pii + """
                  }
                }
              }
            }
            """;
    }

    private static final String OLDEST_ORDER_QUERY =
            "query OldestOrder { orders(first: 1, sortKey: CREATED_AT) { edges { node { id name createdAt } } } }";

    @Override
    public PortalOrderSearch findOrdersByName(String shopDomain, String token, String typedNumber) {
        // The caller passes a number already reduced to [A-Za-z0-9-_]; quoted so a '-' is not an operator.
        String bare = typedNumber.startsWith("#") ? typedNumber.substring(1) : typedNumber;
        ObjectNode vars = mapper.createObjectNode();
        vars.put("queryStr", "name:\"#" + bare + "\" OR name:\"" + bare + "\"");
        OrderPiiTier tier = orderPiiTier(shopDomain, token);
        boolean withPrices = linePricesAllowed(shopDomain);
        List<String> denied = new ArrayList<>();
        while (true) {
            JsonNode response = postGraphQL(shopDomain, token, portalOrderQuery(tier, withPrices), vars);
            if (withPrices && hasMaxCostExceeded(response)) {
                withPrices = noLinePrices(shopDomain, "portal order lookup");
                continue;
            }
            if (tier != OrderPiiTier.NONE && hasAccessDenied(response)) {
                OrderPiiTier lower = tier.lower();
                log.warn("Shopify portal lookup: ACCESS_DENIED for customer data at tier {} on {} — retrying at {}",
                         tier, shopDomain, lower);
                orderPiiTiers.put(shopDomain, new CachedTier(lower, Instant.now().plus(PII_TIER_TTL)));
                denied.add(tier.name());
                tier = lower;
                continue;
            }
            JsonNode errors = response.get("errors");
            if (errors != null && errors.isArray() && errors.size() > 0) {
                // Codes only (extensions.code) — never the messages or the body.
                throw new ShopifyGraphQLErrorException("Shopify GraphQL error on the portal order lookup",
                                                       graphQLErrorCodes(errors));
            }
            JsonNode data = response.get("data");
            if (data == null) throw new ShopifyException("Shopify GraphQL response has no data field");
            return new PortalOrderSearch(parseOrders(data.path("orders")), tier != OrderPiiTier.NONE, List.copyOf(denied));
        }
    }

    @Override
    public java.util.Optional<Order> oldestOrder(String shopDomain, String token) {
        JsonNode data = executeGraphQL(shopDomain, token, OLDEST_ORDER_QUERY, mapper.createObjectNode());
        List<Order> orders = parseOrders(data.path("orders"));
        return orders.isEmpty() ? java.util.Optional.empty() : java.util.Optional.of(orders.get(0));
    }

    /**
     * The tier this store's token can read, from its live scopes (currentAppInstallation.accessScopes —
     * GraphQL, per App Store review 2.2.4), cached per shop domain for {@link #PII_TIER_TTL}. read_customers
     * → FULL, otherwise ADDRESSES. Unknown (the scope query failed) → ADDRESSES for {@link #PII_TIER_TTL_UNKNOWN}:
     * never ask for customer without knowing the scope is there. An ACCESS_DENIED at fetch time lowers the
     * cached tier further (fetchOrdersPage).
     */
    private final ShopifyStoreExistence storeExistence = new ShopifyStoreExistence(ShopifyStoreExistence.http());

    @Override
    public ShopifyStoreExistence.Result checkStoreExists(String shopDomain) {
        return storeExistence.check(shopDomain);
    }

    private static final String STORED_TOKEN_CHECK_QUERY = "query TracedTokenCheck { shop { id } }";

    @Override
    public StoredTokenCheck checkStoredToken(String shopDomain, String token) {
        if (shopDomain == null || token == null || token.isBlank()) return StoredTokenCheck.UNKNOWN;
        String url = "https://" + shopDomain + "/admin/api/" + apiVersion + "/graphql.json";
        ObjectNode body = mapper.createObjectNode().put("query", STORED_TOKEN_CHECK_QUERY);
        body.set("variables", mapper.createObjectNode());
        JsonNode response;
        try {
            // One attempt on the token client (5 s connect / 10 s read) — no Resilience4j retry.
            response = tokenRestClient.post()
                .uri(url)
                .header("X-Shopify-Access-Token", token)
                .header("Content-Type", "application/json")
                .body(body)
                .retrieve()
                .body(JsonNode.class);
        } catch (HttpClientErrorException e) {
            int code = e.getStatusCode().value();
            log.info("Shopify stored-token check shop={} result=http_{}", shopDomain, code);
            return code == 401 ? StoredTokenCheck.INVALID : StoredTokenCheck.UNKNOWN;
        } catch (RuntimeException e) {
            log.info("Shopify stored-token check shop={} result=no_answer ({})", shopDomain, e.getClass().getSimpleName());
            return StoredTokenCheck.UNKNOWN;
        }
        String id = response == null ? "" : response.path("data").path("shop").path("id").asText("");
        if (!id.isEmpty()) return StoredTokenCheck.VALID;
        log.info("Shopify stored-token check shop={} result=no_shop_id", shopDomain);
        return StoredTokenCheck.UNKNOWN;
    }

    @Override
    public void forgetOrderPiiTier(String shopDomain) {
        if (shopDomain != null) orderPiiTiers.remove(shopDomain);
    }

    OrderPiiTier orderPiiTier(String shopDomain, String token) {
        CachedTier cached = orderPiiTiers.get(shopDomain);
        if (cached != null && cached.until().isAfter(Instant.now())) return cached.tier();
        OrderPiiTier tier;
        Duration ttl = PII_TIER_TTL;
        try {
            JsonNode data = executeGraphQL(shopDomain, token, ACCESS_SCOPES_QUERY, mapper.createObjectNode());
            List<String> handles = new ArrayList<>();
            for (JsonNode s : data.path("currentAppInstallation").path("accessScopes")) {
                handles.add(s.path("handle").asText());
            }
            tier = ShopifyGateway.isScopeGranted("read_customers", String.join(",", handles))
                ? OrderPiiTier.FULL : OrderPiiTier.ADDRESSES;
        } catch (RuntimeException e) {
            log.warn("Shopify orders import: could not read access scopes for {} ({}) — not asking for customer data",
                     shopDomain, e.getMessage());
            tier = OrderPiiTier.ADDRESSES;
            ttl = PII_TIER_TTL_UNKNOWN;
        }
        orderPiiTiers.put(shopDomain, new CachedTier(tier, Instant.now().plus(ttl)));
        return tier;
    }

    /** Each error's extensions.code ("NO_CODE" when absent), in order — safe to log. */
    static List<String> graphQLErrorCodes(JsonNode errors) {
        List<String> codes = new ArrayList<>();
        for (JsonNode e : errors) {
            String code = e.path("extensions").path("code").asText("");
            codes.add(code.matches("[A-Za-z0-9_]{1,64}") ? code : "NO_CODE");
        }
        return codes;
    }

    private static boolean hasAccessDenied(JsonNode response) {
        JsonNode errors = response.get("errors");
        if (errors == null || !errors.isArray()) return false;
        for (JsonNode e : errors) {
            if ("ACCESS_DENIED".equals(e.path("extensions").path("code").asText())) return true;
        }
        return false;
    }

    private static final String WEBHOOK_REGISTER_MUTATION = """
            mutation WebhookSubscriptionCreate($topic: WebhookSubscriptionTopic!, $webhookSubscription: WebhookSubscriptionInput!) {
              webhookSubscriptionCreate(topic: $topic, webhookSubscription: $webhookSubscription) {
                userErrors { field message }
                webhookSubscription { id }
              }
            }
            """;

    @Override
    public TokenResponse exchangeSessionToken(String shopDomain, String sessionToken) {
        String url = "https://" + shopDomain + "/admin/oauth/access_token";
        try {
            JsonNode resp = tokenRestClient.post()
                .uri(url)
                .header("Content-Type", "application/json")
                .body(Map.of(
                    "client_id",            clientId,
                    "client_secret",        clientSecret,
                    "grant_type",           "urn:ietf:params:oauth:grant-type:token-exchange",
                    "subject_token",        sessionToken,
                    "subject_token_type",   "urn:ietf:params:oauth:token-type:id_token",
                    "requested_token_type", "urn:shopify:params:oauth:token-type:offline-access-token",
                    // expiring=1 → an EXPIRING offline token (1 h + a 90-day refresh token). Without it
                    // Shopify defaults to expiring=0 and issues a NON-expiring token, which the Admin API
                    // rejects with 403 ("Non-expiring access tokens are no longer accepted") — the Build D
                    // prod bug (test-oaozdwro, 2026-10-08). Same flag exchangeCode() sends.
                    "expiring",             "1"))
                .retrieve()
                .body(JsonNode.class);
            if (resp == null || !resp.has("access_token")) {
                throw new ShopifyException(
                    "Session token exchange response missing access_token from " + shopDomain);
            }
            return expiringOfflineToken(shopDomain, resp);
        } catch (HttpClientErrorException e) {
            log.warn("Shopify session-token exchange rejected ({}): shop={}", e.getStatusCode(), shopDomain);
            throw new ShopifySessionTokenExchangeException(shopDomain,
                "Shopify rejected session token exchange with " + e.getStatusCode());
        } catch (HttpServerErrorException e) {
            log.warn("Shopify session-token exchange 5xx ({}): shop={}", e.getStatusCode(), shopDomain);
            throw new ShopifyTransientException(
                "Shopify session-token exchange server error " + e.getStatusCode() + " for " + shopDomain, e);
        } catch (ResourceAccessException e) {
            log.warn("Shopify session-token exchange timeout: shop={}", shopDomain);
            throw new ShopifyTransientException(
                "Shopify session-token exchange network failure for " + shopDomain, e);
        } catch (ShopifySessionTokenExchangeException | ShopifyTransientException e) {
            throw e;
        } catch (RestClientException e) {
            log.warn("Shopify session-token exchange unexpected error: shop={}", shopDomain, e);
            throw new ShopifyTransientException(
                "Shopify session-token exchange unexpected failure for " + shopDomain, e);
        }
    }

    @Override
    public void registerWebhook(String shopDomain, String token, String topic, String callbackUrl) {
        String gqlTopic = topic.replace("/", "_").toUpperCase();
        ObjectNode webhookInput = mapper.createObjectNode().put("callbackUrl", callbackUrl);
        ObjectNode vars = mapper.createObjectNode()
                .put("topic", gqlTopic)
                .set("webhookSubscription", webhookInput);

        try {
            JsonNode data = executeGraphQL(shopDomain, token, WEBHOOK_REGISTER_MUTATION, vars);
            JsonNode errors = data.path("webhookSubscriptionCreate").path("userErrors");
            if (errors.isArray() && errors.size() > 0) {
                String message = errors.get(0).path("message").asText("");
                // "already taken" means this topic+URL pair is already registered — success
                if (message.toLowerCase().contains("already taken")) {
                    log.debug("Webhook already registered for topic={} shop={}", topic, shopDomain);
                    return;
                }
                throw new ShopifyException("Webhook registration error for topic=" + topic + ": " + message);
            }
            log.info("Registered Shopify webhook topic={} url={} shop={}", topic, callbackUrl, shopDomain);
        } catch (ShopifyException e) {
            // Re-throw registration errors as-is for the job to handle
            throw e;
        }
    }

    private static final String WEBHOOK_LIST_QUERY = """
            {
              webhookSubscriptions(first: 100) {
                nodes {
                  id
                  topic
                  callbackUrl
                }
              }
            }
            """;

    private static final String WEBHOOK_DELETE_MUTATION = """
            mutation WebhookSubscriptionDelete($id: ID!) {
              webhookSubscriptionDelete(id: $id) {
                userErrors { field message }
                deletedWebhookSubscriptionId
              }
            }
            """;

    @Override
    public List<WebhookSubscription> listWebhookSubscriptions(String shopDomain, String token) {
        JsonNode data = executeGraphQL(shopDomain, token, WEBHOOK_LIST_QUERY, mapper.createObjectNode());
        JsonNode nodes = data.path("webhookSubscriptions").path("nodes");
        List<WebhookSubscription> result = new ArrayList<>();
        if (nodes.isArray()) {
            for (JsonNode node : nodes) {
                result.add(new WebhookSubscription(
                    node.path("id").asText(),
                    node.path("topic").asText(),
                    node.path("callbackUrl").asText()));
            }
        }
        return result;
    }

    @Override
    public void deleteWebhookSubscription(String shopDomain, String token, String subscriptionGid) {
        ObjectNode vars = mapper.createObjectNode().put("id", subscriptionGid);
        JsonNode data = executeGraphQL(shopDomain, token, WEBHOOK_DELETE_MUTATION, vars);
        JsonNode errors = data.path("webhookSubscriptionDelete").path("userErrors");
        if (errors.isArray() && errors.size() > 0) {
            log.warn("Shopify webhook delete userError: gid={} shop={} message={}",
                subscriptionGid, shopDomain, errors.get(0).path("message").asText(""));
        }
    }

    @Override
    public TokenResponse exchangeClientCredentials(String shopDomain, String clientId, String clientSecret) {
        String url = "https://" + shopDomain + "/admin/oauth/access_token";
        try {
            JsonNode resp = tokenRestClient.post()
                .uri(url)
                .header("Content-Type", "application/json")
                .body(Map.of(
                    "grant_type",    "client_credentials",
                    "client_id",     clientId,
                    "client_secret", clientSecret))
                .retrieve()
                .body(JsonNode.class);
            if (resp == null || !resp.has("access_token")) {
                throw new ShopifyException(
                    "Client-credentials exchange response missing access_token from " + shopDomain);
            }
            return new TokenResponse(
                resp.get("access_token").asText(),
                null,  // no refresh_token issued for client-credentials grant
                resp.path("expires_in").asLong(86399),
                0,     // no refresh_token_expires_in
                null); // CC exchange response has no scope field — callers must read the real
                       // granted scopes separately via fetchGrantedScopes(shopDomain, accessToken)
        } catch (HttpClientErrorException e) {
            // 4xx — app/store not permitted, wrong credentials, app not installed, etc.
            log.warn("Shopify CC exchange rejected ({}): shop={}", e.getStatusCode(), shopDomain);
            throw new ShopifyStoreNeedsReauthException(shopDomain,
                "Shopify rejected client-credentials exchange with " + e.getStatusCode()
                + ": " + e.getResponseBodyAsString());
        } catch (HttpServerErrorException e) {
            // 5xx — Shopify-side issue
            log.warn("Shopify CC exchange 5xx ({}): shop={}", e.getStatusCode(), shopDomain);
            throw new ShopifyTransientException(
                "Shopify CC exchange server error " + e.getStatusCode() + " for " + shopDomain, e);
        } catch (ResourceAccessException e) {
            // timeout or connection reset
            log.warn("Shopify CC exchange timeout/connection-reset: shop={}", shopDomain);
            throw new ShopifyTransientException(
                "Shopify CC exchange network failure for " + shopDomain, e);
        } catch (ShopifyStoreNeedsReauthException | ShopifyTransientException e) {
            throw e; // already classified above
        } catch (RestClientException e) {
            // any other HTTP anomaly — treat as transient
            log.warn("Shopify CC exchange unexpected error: shop={}", shopDomain, e);
            throw new ShopifyTransientException(
                "Shopify CC exchange unexpected failure for " + shopDomain, e);
        }
    }

    // ---- FR-17: inventory sync -------------------------------------------

    @Override
    public String resolveInventoryItemId(String shopDomain, String token, String variantGid) {
        String query = """
                query VariantInventoryItem($id: ID!) {
                  productVariant(id: $id) {
                    inventoryItem { id }
                  }
                }
                """;
        String endpointUrl = "https://" + shopDomain + "/admin/api/" + apiVersion + "/graphql.json";
        ObjectNode vars = mapper.createObjectNode().put("id", variantGid);
        // executeGraphQL already strips the outer "data" envelope — result is {"productVariant":{...}}
        JsonNode data = executeGraphQL(shopDomain, token, query, vars);

        JsonNode productVariantNode = data.path("productVariant");

        if (productVariantNode.isMissingNode() || productVariantNode.isNull()) {
            String scopes = fetchGrantedScopes(shopDomain, token);
            log.warn("Shopify resolveInventoryItemId: productVariant=null | variant={} | url={} | scopes={} | query={} | data={}",
                     variantGid, endpointUrl, scopes, query, data);
            throw new ShopifyException(
                "productVariant not found for " + variantGid
                + " (wrong GID, store mismatch, or missing read_products scope)"
                + (scopes != null ? " | token scopes: " + scopes : ""));
        }

        JsonNode itemId = productVariantNode.path("inventoryItem").path("id");
        if (itemId.isMissingNode() || itemId.isNull()) {
            String scopes = fetchGrantedScopes(shopDomain, token);
            log.warn("Shopify resolveInventoryItemId: inventoryItem=null | variant={} | url={} | scopes={} | query={} | data={}",
                     variantGid, endpointUrl, scopes, query, data);
            throw new ShopifyException(
                "productVariant.inventoryItem is null for " + variantGid
                + " — token predates read_inventory/write_inventory scope; store must reinstall app to issue a new token"
                + (scopes != null ? " | token scopes: " + scopes : ""));
        }

        return itemId.asText();
    }

    // ---- FR-17 v2: increment-only inventory sync -------------------------
    //
    // @idempotent(key: $idempotencyKey) — mandatory as of API 2026-04 on all three mutations
    // below plus locationDeactivate (Shopify changelog "Making idempotency mandatory for
    // inventory adjustments and refund mutations", effective 2025-12-12; confirmed against
    // production 2026-08-01: "The @idempotent directive is required for this mutation but was
    // not provided"). An earlier revision added a bare "@idempotent" token with no key and was
    // removed as decorative (2026-07-30) — that removal is what THIS reinstates correctly.
    // The key is generated by ShopifyGateway.idempotencyKey() from the SAME
    // (tenantId, triggerType, triggerId, variantId, locationId) tuple as the DB claim-row
    // unique constraint in ShopifyInventoryService/ShopifyInventoryReconcileService, computed
    // by the CALLER (which has that tuple in scope) and passed in here — so a retry of the
    // same claimed operation reuses the same key (Shopify dedupes server-side) and a genuinely
    // different operation gets a different one, keeping Shopify's notion of "same operation"
    // and our DB's in agreement. This is defense in depth ON TOP OF the DB claim-row guard,
    // not instead of it.

    private static final String INVENTORY_ACTIVATE_MUTATION = """
            mutation InventoryActivate($inventoryItemId: ID!, $locationId: ID!, $idempotencyKey: String!) {
              inventoryActivate(inventoryItemId: $inventoryItemId, locationId: $locationId) @idempotent(key: $idempotencyKey) {
                inventoryLevel { id }
                userErrors { field message }
              }
            }
            """;

    @Override
    public void activateInventoryItem(String shopDomain, String token, String inventoryItemGid,
                                       String locationGid, String idempotencyKey) {
        ObjectNode vars = mapper.createObjectNode()
            .put("inventoryItemId", inventoryItemGid)
            .put("locationId", locationGid)
            .put("idempotencyKey", idempotencyKey);
        JsonNode data = executeGraphQL(shopDomain, token, INVENTORY_ACTIVATE_MUTATION, vars);
        JsonNode userErrors = data.path("inventoryActivate").path("userErrors");
        if (userErrors.isArray() && !userErrors.isEmpty()) {
            String msg = userErrors.get(0).path("message").asText("unknown error");
            // Idempotent: tolerate "already active" — the whole point of calling this
            // before every on_hand write is that repeats must be harmless.
            if (msg.toLowerCase().contains("already")) {
                log.debug("inventoryActivate already-active for item={} location={}", inventoryItemGid, locationGid);
                return;
            }
            throw new ShopifyException("inventoryActivate failed: " + msg);
        }
    }

    private static final String INVENTORY_ADJUST_QUANTITIES_MUTATION = """
            mutation InventoryAdjustQuantities($input: InventoryAdjustQuantitiesInput!, $idempotencyKey: String!) {
              inventoryAdjustQuantities(input: $input) @idempotent(key: $idempotencyKey) {
                inventoryAdjustmentGroup { createdAt }
                userErrors { field message code }
              }
            }
            """;

    @Override
    public void adjustInventoryQuantities(String shopDomain, String token, String inventoryItemGid,
                                           String locationGid, int positiveDelta, String reason,
                                           String idempotencyKey) {
        // FR-17 v2 hard rule: increment-only. This check runs BEFORE any network call —
        // no code path may ever send a non-positive delta to Shopify.
        if (positiveDelta <= 0) {
            throw new IllegalArgumentException(
                "adjustInventoryQuantities requires a positive delta (FR-17 v2 increment-only); got " + positiveDelta);
        }

        // changeFromQuantity (Shopify API 2026-01+, InventoryChangeInput): the field is
        // nullable in the schema, but Shopify's resolver requires the argument KEY to be
        // present regardless of value — omitting it entirely fails with "InventoryChangeInput
        // must include the following argument: changeFromQuantity" (confirmed against
        // production 2026-07-31; the earlier spec's assumption that this argument had been
        // REMOVED in 2026-04 was backwards — it was ADDED in 2026-01 and is mandatory to at
        // least acknowledge). We read the CURRENT "available" quantity right before the write
        // and pass it as the compare-and-swap baseline — Shopify's own guidance is "avoid
        // opting out unless justified" — so a merchant editing stock in the admin UI between
        // our read and this write causes a clean CHANGE_FROM_QUANTITY_STALE userError (handled
        // by the existing generic error path below, recorded 'failed', retried next reconnect)
        // instead of silently layering our delta on a number we never actually observed.
        Integer changeFromQuantity;
        try {
            changeFromQuantity = currentAvailableQuantityOrNull(shopDomain, token, locationGid, inventoryItemGid);
        } catch (RuntimeException e) {
            throw new ShopifyAdjustFailedException(ShopifyAdjustFailedException.FailureClass.NEVER_SENT, null,
                "Could not read the current quantity before the adjust (adjust not sent): " + messageOf(e), e);
        }
        // Part D P2 (2026-11-08): no active level at the location (inactive, never created, item gone) → nothing is
        // sent. Before P2 a missing level read as available 0 and the +N went out with baseline 0 — Shopify applied
        // it to the HIDDEN inactive level with no error (dev store, activation.py q1c). Never an increment without
        // a baseline.
        if (changeFromQuantity == null) throw new ShopifyMainLevelInactiveException("Adjust");
        sendAdjust(shopDomain, token, inventoryItemGid, locationGid, positiveDelta, reason, idempotencyKey,
            changeFromQuantity, false);
    }

    @Override
    public void resendInventoryAdjustment(String shopDomain, String token, String inventoryItemGid,
                                          String locationGid, int positiveDelta, String reason,
                                          String idempotencyKey, Integer changeFromQuantity) {
        // Same FR-17 v2 guard as adjustInventoryQuantities — before any network call.
        if (positiveDelta <= 0) {
            throw new IllegalArgumentException(
                "resendInventoryAdjustment requires a positive delta (FR-17 v2 increment-only); got " + positiveDelta);
        }
        sendAdjust(shopDomain, token, inventoryItemGid, locationGid, positiveDelta, reason, idempotencyKey,
            changeFromQuantity, true);
    }

    /**
     * The inventoryAdjustQuantities mutation itself — ONE HTTP attempt (Part D fix P1, 2026-11-08), every failure
     * classified (see ShopifyAdjustFailedException) and carrying the changeFromQuantity that was sent.
     *
     * <p>It deliberately does NOT go through executeGraphQL(): that transport's Resilience4j retry silently re-sends
     * the same body after a read timeout, and with changeFromQuantity set an identical re-send of an adjust that
     * LANDED answers CHANGE_FROM_QUANTITY_STALE (Move S0, 2026-11-07) — which used to be classed REJECTED and
     * retried with a new key: the +N applied twice. Classification (same shape as pushTransferOut / the piece
     * transport):
     * <ul>
     *   <li>HTTP 4xx, or top-level errors that are ALL THROTTLED with no data → REJECTED (Shopify did not run it);</li>
     *   <li>a connection that was never made (refused, unknown host, connect timeout) → NEVER_SENT;</li>
     *   <li>5xx, read timeout, reset, any other top-level GraphQL error, an empty / unreadable body, no data →
     *       AMBIGUOUS;</li>
     *   <li>a userError → REJECTED (a first send with a baseline: Shopify checks the baseline before anything is
     *       applied).</li>
     * </ul>
     *
     * <p>{@code recoveryCheck} is true ONLY for {@link #resendInventoryAdjustment} — the identical re-send of an
     * ambiguous claim. Its answer says nothing definite about the FIRST send, so it is never REJECTED or
     * NEVER_SENT: a userError (CHANGE_FROM_QUANTITY_STALE, an idempotency code, anything) or a non-THROTTLED
     * top-level error / no data → AMBIGUOUS with {@code probeStale} set (stop — a person checks Shopify); a 4xx,
     * THROTTLED, a connection never made, a 5xx or a timeout → AMBIGUOUS without it (the claim stays a
     * recovery-check candidate, re-sent identically while the key window lasts).
     */
    private void sendAdjust(String shopDomain, String token, String inventoryItemGid, String locationGid,
                            int positiveDelta, String reason, String idempotencyKey, Integer changeFromQuantity,
                            boolean recoveryCheck) {
        ObjectNode change = buildInventoryChange(inventoryItemGid, locationGid, positiveDelta, changeFromQuantity);
        ObjectNode input = mapper.createObjectNode()
            .put("reason", reason)
            .put("name", "available");
        input.set("changes", mapper.createArrayNode().add(change));
        ObjectNode vars = mapper.createObjectNode();
        vars.set("input", input);
        vars.put("idempotencyKey", idempotencyKey);

        JsonNode data = postAdjustOnce(shopDomain, token, vars, changeFromQuantity, recoveryCheck);
        JsonNode userErrors = data.path("inventoryAdjustQuantities").path("userErrors");
        if (userErrors.isArray() && !userErrors.isEmpty()) {
            String msg = userErrors.get(0).path("message").asText("unknown error");
            String code = userErrors.get(0).path("code").asText("");
            if (recoveryCheck) {
                throw new ShopifyAdjustFailedException(ShopifyAdjustFailedException.FailureClass.AMBIGUOUS,
                    changeFromQuantity, "Recovery check answered" + (code.isBlank() ? "" : " " + code) + ": " + msg
                    + " — the first send may have landed; not sent again, check Shopify", null, true);
            }
            throw new ShopifyAdjustFailedException(ShopifyAdjustFailedException.FailureClass.REJECTED,
                changeFromQuantity, "inventoryAdjustQuantities failed: " + msg, null);
        }
    }

    /** The single HTTP attempt of {@link #sendAdjust}; returns {@code data} or throws a classified failure. */
    private JsonNode postAdjustOnce(String shopDomain, String token, ObjectNode vars, Integer changeFromQuantity,
                                    boolean recoveryCheck) {
        String url = "https://" + shopDomain + "/admin/api/" + apiVersion + "/graphql.json";
        ObjectNode body = mapper.createObjectNode().put("query", INVENTORY_ADJUST_QUANTITIES_MUTATION).set("variables", vars);
        JsonNode response;
        try {
            response = restClient.post()
                .uri(url)
                .header("X-Shopify-Access-Token", token)
                .header("Content-Type", "application/json")
                .body(body)
                .retrieve()
                .body(JsonNode.class);
        } catch (HttpClientErrorException e) {
            throw adjustFailure(ShopifyAdjustFailedException.FailureClass.REJECTED, false, recoveryCheck,
                changeFromQuantity, "Shopify GraphQL HTTP " + e.getStatusCode().value() + " for " + shopDomain, e);
        } catch (HttpServerErrorException e) {
            throw adjustFailure(ShopifyAdjustFailedException.FailureClass.AMBIGUOUS, false, recoveryCheck,
                changeFromQuantity, "Shopify GraphQL HTTP " + e.getStatusCode().value() + " from " + shopDomain
                + " — not confirmed", e);
        } catch (ResourceAccessException e) {
            throw adjustFailure(neverConnected(e) ? ShopifyAdjustFailedException.FailureClass.NEVER_SENT
                    : ShopifyAdjustFailedException.FailureClass.AMBIGUOUS, false, recoveryCheck, changeFromQuantity,
                "No confirmed response from " + shopDomain + ": " + messageOf(e), e);
        } catch (RestClientException e) {
            throw adjustFailure(ShopifyAdjustFailedException.FailureClass.AMBIGUOUS, false, recoveryCheck,
                changeFromQuantity, "Unclassifiable response from " + shopDomain + ": " + messageOf(e), e);
        }
        if (response == null) {
            throw adjustFailure(ShopifyAdjustFailedException.FailureClass.AMBIGUOUS, false, recoveryCheck,
                changeFromQuantity, "Null response body from " + shopDomain + " — not confirmed", null);
        }
        JsonNode errors = response.get("errors");
        if (errors != null && errors.isArray() && errors.size() > 0) {
            boolean onlyThrottled = true;
            for (JsonNode err : errors) {
                if (!"THROTTLED".equals(err.path("extensions").path("code").asText(""))) { onlyThrottled = false; break; }
            }
            JsonNode throttledData = response.get("data");
            if (onlyThrottled && (throttledData == null || throttledData.isNull())) {
                throw adjustFailure(ShopifyAdjustFailedException.FailureClass.REJECTED, false, recoveryCheck,
                    changeFromQuantity, "Shopify GraphQL error (THROTTLED): not executed by Shopify", null);
            }
            String code = errors.get(0).path("extensions").path("code").asText("");
            throw adjustFailure(ShopifyAdjustFailedException.FailureClass.AMBIGUOUS, true, recoveryCheck,
                changeFromQuantity, "Shopify GraphQL error" + (code.isBlank() ? "" : " (" + code + ")") + ": "
                + errors.get(0).path("message").asText() + " — not confirmed", null);
        }
        JsonNode data = response.get("data");
        if (data == null || data.isNull()) {
            throw adjustFailure(ShopifyAdjustFailedException.FailureClass.AMBIGUOUS, true, recoveryCheck,
                changeFromQuantity, "Response had no data field from " + shopDomain + " — not confirmed", null);
        }
        return data;
    }

    /**
     * One classified adjust failure. On a recovery check nothing is definite about the FIRST send: REJECTED and
     * NEVER_SENT become AMBIGUOUS (the claim stays a recovery-check candidate), and an answer that means "Shopify
     * did not replay a success" ({@code stopsRecoveryCheck}) also sets probeStale.
     */
    private static ShopifyAdjustFailedException adjustFailure(ShopifyAdjustFailedException.FailureClass cls,
                                                              boolean stopsRecoveryCheck, boolean recoveryCheck,
                                                              Integer changeFromQuantity, String message, Throwable cause) {
        if (!recoveryCheck) return new ShopifyAdjustFailedException(cls, changeFromQuantity, message, cause);
        return new ShopifyAdjustFailedException(ShopifyAdjustFailedException.FailureClass.AMBIGUOUS, changeFromQuantity,
            (stopsRecoveryCheck ? "Recovery check: " + message + " — the first send may have landed; not sent again, check Shopify"
                                : "Recovery check: " + message), cause, stopsRecoveryCheck);
    }

    /** A connection that was never made — nothing left Traced. */
    private static boolean neverConnected(ResourceAccessException e) {
        for (Throwable c = e.getCause(); c != null; c = c.getCause()) {
            if (c instanceof java.net.ConnectException || c instanceof java.net.UnknownHostException
                    || c instanceof java.net.NoRouteToHostException
                    || (c instanceof java.net.SocketTimeoutException
                        && c.getMessage() != null && c.getMessage().toLowerCase().contains("connect timed out"))) {
                return true;
            }
        }
        return false;
    }

    ObjectNode buildInventoryChange(String inventoryItemGid, String locationGid,
                                     int positiveDelta, Integer changeFromQuantity) {
        ObjectNode change = mapper.createObjectNode()
            .put("delta", positiveDelta)
            .put("inventoryItemId", inventoryItemGid)
            .put("locationId", locationGid);
        if (changeFromQuantity != null) {
            change.put("changeFromQuantity", changeFromQuantity);
        } else {
            change.putNull("changeFromQuantity");
        }
        return change;
    }

    /** Reads the current "available" quantity for one inventory item at one location,
     *  immediately before a compare-and-swap write. Returns null when the item has no ACTIVE
     *  level there — inventoryLevel(locationId:) answers null for an inactive level (dev store
     *  2026-11-08, part-d-p2/level_shape.py), and for one never created — or the item is gone.
     *  Part D P2: every caller then sends NOTHING (ShopifyMainLevelInactiveException). Before P2
     *  this went through fetchAvailableQuantities, which reads a null level as available 0, so a
     *  write went out with baseline 0 onto the hidden level. */
    private Integer currentAvailableQuantityOrNull(String shopDomain, String token,
                                                     String locationGid, String inventoryItemGid) {
        ObjectNode vars = mapper.createObjectNode();
        vars.set("ids", mapper.createArrayNode().add(inventoryItemGid));
        vars.put("locationId", locationGid);
        JsonNode nodes = executeGraphQL(shopDomain, token, INVENTORY_LEVELS_QUERY, vars).path("nodes");
        for (JsonNode node : nodes) {
            if (node == null || node.isNull() || !inventoryItemGid.equals(node.path("id").asText(null))) continue;
            JsonNode level = node.path("inventoryLevel");
            if (level.isMissingNode() || level.isNull()) return null;
            for (JsonNode q : level.path("quantities")) {
                if ("available".equals(q.path("name").asText(""))) return q.path("quantity").asInt(0);
            }
            return 0;   // an active level with no "available" entry reads 0, as before
        }
        return null;
    }

    private static final String MAIN_LEVEL_ACTIVE_QUERY = """
            query TracedMainLevelActive($ids: [ID!]!, $locationId: ID!) {
              nodes(ids: $ids) {
                ... on InventoryItem {
                  id
                  inventoryLevel(locationId: $locationId) { id }
                }
              }
            }
            """;

    /** Part D P3 audit read — validated against Admin API 2026-04 (Shopify toolkit). Read-only: no mutation. */
    static final String MAIN_LEVEL_AUDIT_QUERY = """
            query TracedMainLevelAudit($ids: [ID!]!) {
              nodes(ids: $ids) {
                ... on InventoryItem {
                  id
                  sku
                  inventoryLevels(first: 20, includeInactive: true) {
                    pageInfo { hasNextPage }
                    nodes { isActive location { id } quantities(names: ["available", "on_hand"]) { name quantity } }
                  }
                }
              }
            }
            """;

    @Override
    public List<MainLevelAudit> auditMainLevels(String shopDomain, String token, String locationGid,
                                                List<String> inventoryItemGids) {
        if (inventoryItemGids.isEmpty()) return List.of();
        if (inventoryItemGids.size() > MAIN_LEVEL_AUDIT_BATCH) {
            throw new IllegalArgumentException("auditMainLevels: at most " + MAIN_LEVEL_AUDIT_BATCH + " items per request");
        }
        ObjectNode vars = mapper.createObjectNode();
        vars.set("ids", mapper.valueToTree(inventoryItemGids));
        // reserveCost 400: the transport's proactive slow-down waits until 400 points are back in the bucket.
        JsonNode response = postGraphQL(shopDomain, token, MAIN_LEVEL_AUDIT_QUERY, vars, 400);
        JsonNode errors = response.get("errors");
        if (errors != null && errors.isArray() && !errors.isEmpty()) {
            throw new ShopifyException("Shopify GraphQL error: " + errors.get(0).path("message").asText());
        }
        JsonNode nodes = response.path("data").path("nodes");
        if (!nodes.isArray()) throw new ShopifyException("Main level audit: no nodes in the answer");
        java.util.Map<String, JsonNode> byId = new java.util.HashMap<>();
        for (JsonNode n : nodes) {
            if (n != null && !n.isNull() && n.hasNonNull("id")) byId.put(n.path("id").asText(), n);
        }
        List<MainLevelAudit> out = new ArrayList<>();
        for (String item : inventoryItemGids) {
            JsonNode n = byId.get(item);
            if (n == null) { out.add(new MainLevelAudit(item, null, "item_gone", null, null)); continue; }
            String sku = n.path("sku").isTextual() ? n.path("sku").asText() : null;
            JsonNode levels = n.path("inventoryLevels");
            JsonNode main = null;
            for (JsonNode lv : levels.path("nodes")) {
                if (locationGid.equals(lv.path("location").path("id").asText(null))) { main = lv; break; }
            }
            if (main == null) {
                boolean more = levels.path("pageInfo").path("hasNextPage").asBoolean(false);
                out.add(new MainLevelAudit(item, sku, more ? "unknown" : "missing", null, null));
                continue;
            }
            Integer available = null, onHand = null;
            for (JsonNode q : main.path("quantities")) {
                String name = q.path("name").asText("");
                if ("available".equals(name)) available = q.path("quantity").asInt(0);
                else if ("on_hand".equals(name)) onHand = q.path("quantity").asInt(0);
            }
            out.add(new MainLevelAudit(item, sku, main.path("isActive").asBoolean(false) ? "active" : "inactive",
                available, onHand));
        }
        return out;
    }

    @Override
    public java.util.Set<String> inactiveMainLevels(String shopDomain, String token, String locationGid,
                                                    java.util.Collection<String> inventoryItemGids) {
        java.util.Set<String> wanted = new java.util.LinkedHashSet<>();
        for (String id : inventoryItemGids) if (id != null && !id.isBlank()) wanted.add(id);
        java.util.Set<String> active = new java.util.HashSet<>();
        try {
            for (List<String> chunk : chunks(new ArrayList<>(wanted), MAX_INPUT_ARRAY)) {
                ObjectNode vars = mapper.createObjectNode();
                vars.set("ids", mapper.valueToTree(chunk));
                vars.put("locationId", locationGid);
                JsonNode data = executeGraphQL(shopDomain, token, MAIN_LEVEL_ACTIVE_QUERY, vars);
                JsonNode nodes = data == null ? null : data.path("nodes");
                if (nodes == null || !nodes.isArray()) {
                    throw new ShopifyException("level check: no nodes in the answer");
                }
                for (JsonNode node : nodes) {
                    if (node == null || node.isNull()) continue;
                    JsonNode level = node.path("inventoryLevel");
                    if (!level.isMissingNode() && !level.isNull()) active.add(node.path("id").asText(""));
                }
            }
        } catch (RuntimeException e) {
            throw new ShopifyException("Could not check the item's level at the Traced location (nothing sent): "
                + messageOf(e), e);
        }
        java.util.Set<String> inactive = new java.util.LinkedHashSet<>(wanted);
        inactive.removeAll(active);
        return inactive;
    }

    private static final String INVENTORY_MOVE_QUANTITIES_MUTATION = """
            mutation InventoryMoveQuantities($input: InventoryMoveQuantitiesInput!, $idempotencyKey: String!) {
              inventoryMoveQuantities(input: $input) @idempotent(key: $idempotencyKey) {
                inventoryAdjustmentGroup { createdAt }
                userErrors { field message code }
              }
            }
            """;

    @Override
    public JsonNode moveAvailableToDamaged(String shopDomain, String token, String inventoryItemGid,
                                        String locationGid, int quantity, String reason,
                                        String referenceDocumentUri, String idempotencyKey) {
        if (quantity <= 0) {
            throw new IllegalArgumentException(
                "moveAvailableToDamaged requires a positive quantity; got " + quantity);
        }
        // "from" (available) carries the current baseline (compare-and-swap, read fresh); "to"
        // (damaged) has no meaningful baseline and opts out with null — see adjustInventoryQuantities.
        Integer fromBaseline;
        try {
            fromBaseline = currentAvailableQuantityOrNull(shopDomain, token, locationGid, inventoryItemGid);
        } catch (RuntimeException e) {
            // Only a read failed — the move was never sent: definite.
            throw new ShopifyException("Damage move not sent — could not read the current quantity: " + e.getMessage(), e);
        }
        // Part D P2: no active level → nothing sent (backstop — the piece engine checks inactiveMainLevels first).
        if (fromBaseline == null) throw new ShopifyMainLevelInactiveException("Damage move");
        return sendPieceMove("Damage move", shopDomain, token, inventoryItemGid, locationGid, quantity, reason,
            "available", fromBaseline, "damaged", referenceDocumentUri, idempotencyKey);
    }

    @Override
    public JsonNode moveDamagedToAvailable(String shopDomain, String token, String inventoryItemGid,
                                       String locationGid, int quantity, String reason,
                                       String referenceDocumentUri, String idempotencyKey) {
        if (quantity <= 0) {
            throw new IllegalArgumentException("moveDamagedToAvailable requires a positive quantity; got " + quantity);
        }
        // No baseline read for "damaged" — both sides opt out of compare-and-swap (null); an
        // insufficient damaged quantity comes back as a userError (definite).
        return sendPieceMove("Damage restore", shopDomain, token, inventoryItemGid, locationGid, quantity, reason,
            "damaged", null, "available", referenceDocumentUri, idempotencyKey);
    }

    private static final String PIECE_INCREMENT_MUTATION = """
            mutation PieceIncrement($input: InventoryAdjustQuantitiesInput!, $idempotencyKey: String!) {
              inventoryAdjustQuantities(input: $input) @idempotent(key: $idempotencyKey) {
                inventoryAdjustmentGroup { createdAt }
                userErrors { field message code }
              }
            }
            """;

    @Override
    public void pushPieceIncrement(String shopDomain, String token, String inventoryItemGid,
                                   String locationGid, int positiveDelta, String reason,
                                   String referenceDocumentUri, String idempotencyKey) {
        // FR-17 v2: an increment — positive only, checked BEFORE any network call.
        if (positiveDelta <= 0) {
            throw new IllegalArgumentException(
                "pushPieceIncrement requires a positive delta; got " + positiveDelta);
        }
        ObjectNode change = mapper.createObjectNode()
            .put("delta", positiveDelta)
            .put("inventoryItemId", inventoryItemGid)
            .put("locationId", locationGid);
        change.putNull("changeFromQuantity");
        ObjectNode input = mapper.createObjectNode()
            .put("reason", reason)
            .put("name", "available")
            .put("referenceDocumentUri", referenceDocumentUri);
        input.set("changes", mapper.createArrayNode().add(change));
        ObjectNode vars = mapper.createObjectNode();
        vars.set("input", input);
        vars.put("idempotencyKey", idempotencyKey);
        JsonNode data = postPieceMutationOnce("Piece increment", shopDomain, token, PIECE_INCREMENT_MUTATION, vars);
        JsonNode userErrors = data.path("inventoryAdjustQuantities").path("userErrors");
        if (userErrors.isArray() && !userErrors.isEmpty()) {
            throw new ShopifyException("Piece increment failed: " + userErrors.get(0).path("message").asText("unknown error"));
        }
    }

    /** One piece moved between two states at the same location (inventoryMoveQuantities) — the
     *  damage move (available → damaged) and its reverse. Never a decrement: on_hand is unchanged.
     *  Shopify requires a ledgerDocumentUri on every terminal whose quantity name is not "available"
     *  (InventoryMoveQuantityTerminalInput, 2026-04 — a userError without it; the production damage
     *  moves of 2026-10-10 failed on exactly this). Returns the inventoryMoveQuantities payload. */
    private JsonNode sendPieceMove(String label, String shopDomain, String token, String inventoryItemGid,
                               String locationGid, int quantity, String reason, String fromName,
                               Integer fromBaseline, String toName, String referenceDocumentUri,
                               String idempotencyKey) {
        ObjectNode from = mapper.createObjectNode().put("name", fromName).put("locationId", locationGid);
        if (!"available".equals(fromName)) from.put("ledgerDocumentUri", referenceDocumentUri);
        if (fromBaseline != null) {
            from.put("changeFromQuantity", fromBaseline);
        } else {
            from.putNull("changeFromQuantity");
        }
        ObjectNode to = mapper.createObjectNode().put("name", toName).put("locationId", locationGid);
        if (!"available".equals(toName)) to.put("ledgerDocumentUri", referenceDocumentUri);
        to.putNull("changeFromQuantity");
        ObjectNode change = mapper.createObjectNode()
            .put("inventoryItemId", inventoryItemGid)
            .put("quantity", quantity);
        change.set("from", from);
        change.set("to", to);
        ObjectNode input = mapper.createObjectNode()
            .put("reason", reason)
            .put("referenceDocumentUri", referenceDocumentUri);
        input.set("changes", mapper.createArrayNode().add(change));
        ObjectNode vars = mapper.createObjectNode();
        vars.set("input", input);
        vars.put("idempotencyKey", idempotencyKey);
        JsonNode data = postPieceMutationOnce(label, shopDomain, token, INVENTORY_MOVE_QUANTITIES_MUTATION, vars);
        JsonNode userErrors = data.path("inventoryMoveQuantities").path("userErrors");
        if (userErrors.isArray() && !userErrors.isEmpty()) {
            // Insufficient quantity and any other userError fail cleanly — definite, never forced.
            throw new ShopifyException("inventoryMoveQuantities failed: "
                + userErrors.get(0).path("message").asText("unknown error"));
        }
        return data.path("inventoryMoveQuantities");
    }

    /**
     * The single-attempt transport of the piece-sync MOVES and the +1 (never a decrement — each
     * named decrement keeps its own code). Exactly one HTTP attempt, no Resilience4j retry, no
     * throttle wait; classified like pushTransferOut: HTTP 4xx and THROTTLED-only-with-no-data →
     * ShopifyException (definite); 5xx, timeouts, connection errors, any other top-level GraphQL
     * error, an empty / unreadable body → ShopifyAmbiguousException. Returns the data node.
     */
    private JsonNode postPieceMutationOnce(String label, String shopDomain, String token, String mutation,
                                           ObjectNode vars) {
        String url = "https://" + shopDomain + "/admin/api/" + apiVersion + "/graphql.json";
        ObjectNode body = mapper.createObjectNode().put("query", mutation).set("variables", vars);
        JsonNode response;
        try {
            response = restClient.post()
                .uri(url)
                .header("X-Shopify-Access-Token", token)
                .header("Content-Type", "application/json")
                .body(body)
                .retrieve()
                .body(JsonNode.class);
        } catch (HttpClientErrorException e) {
            throw new ShopifyException(
                label + " HTTP " + e.getStatusCode().value() + " for " + shopDomain + ": " + e.getResponseBodyAsString(), e);
        } catch (HttpServerErrorException e) {
            throw new ShopifyAmbiguousException(
                label + " HTTP " + e.getStatusCode().value() + " from " + shopDomain + " — not confirmed", e);
        } catch (ResourceAccessException e) {
            throw new ShopifyAmbiguousException(label + ": no confirmed response from " + shopDomain, e);
        } catch (RestClientException e) {
            throw new ShopifyAmbiguousException(
                label + ": unclassifiable response from " + shopDomain + ": " + e.getMessage(), e);
        }
        if (response == null) {
            throw new ShopifyAmbiguousException(label + ": null response body from " + shopDomain);
        }
        JsonNode errors = response.get("errors");
        if (errors != null && errors.isArray() && errors.size() > 0) {
            boolean onlyThrottled = true;
            for (JsonNode err : errors) {
                if (!"THROTTLED".equals(err.path("extensions").path("code").asText(""))) { onlyThrottled = false; break; }
            }
            JsonNode throttledData = response.get("data");
            if (onlyThrottled && (throttledData == null || throttledData.isNull())) {
                throw new ShopifyException(label + " GraphQL error (THROTTLED): not executed by Shopify");
            }
            String code = errors.get(0).path("extensions").path("code").asText("");
            throw new ShopifyAmbiguousException(label + " GraphQL error"
                + (code.isBlank() ? "" : " (" + code + ")") + ": "
                + errors.get(0).path("message").asText() + " — not confirmed");
        }
        JsonNode data = response.get("data");
        if (data == null || data.isNull()) {
            throw new ShopifyAmbiguousException(label + ": response had no data field from " + shopDomain);
        }
        return data;
    }

    private static final String STOCK_TAKE_WRITE_OFF_MUTATION = """
            mutation StockTakeWriteOff($input: InventoryAdjustQuantitiesInput!, $idempotencyKey: String!) {
              inventoryAdjustQuantities(input: $input) @idempotent(key: $idempotencyKey) {
                inventoryAdjustmentGroup { createdAt }
                userErrors { field message code }
              }
            }
            """;

    /**
     * FR-21 Step 5. Deliberately self-contained — does NOT call the shared executeGraphQL()
     * helper (used by every other mutation in this class). executeGraphQL() wraps its call
     * in Retry.decorateSupplier(retry, ...), and `retry` is configured with
     * .retryExceptions(ResourceAccessException.class) — i.e. it silently re-sends up to 3
     * times on a connection/read timeout before any exception ever reaches the caller. That's
     * fine for every other mutation here (protected by @idempotent + a positive/move-only
     * shape), but it would defeat the whole point of this method: a caller that wants to
     * classify ONE unambiguous outcome (definitive vs. ambiguous) cannot do that if the
     * timeout it sees is already the LAST of three silent physical sends. Exactly one HTTP
     * attempt, full stop — see the interface javadoc for the retry-safety rationale.
     */
    @Override
    public void pushStockTakeWriteOff(String shopDomain, String token, List<InventoryDelta> deltas,
                                       String locationGid, String referenceDocumentUri, String idempotencyKey) {
        if (deltas == null || deltas.isEmpty()) {
            throw new IllegalArgumentException("pushStockTakeWriteOff requires at least one delta");
        }
        for (InventoryDelta d : deltas) {
            if (d.negativeDelta() >= 0) {
                throw new IllegalArgumentException(
                    "pushStockTakeWriteOff requires a negative delta per variant; got "
                    + d.negativeDelta() + " for " + d.inventoryItemGid());
            }
        }

        ArrayNode changes = mapper.createArrayNode();
        for (InventoryDelta d : deltas) {
            ObjectNode change = mapper.createObjectNode()
                .put("delta", d.negativeDelta())
                .put("inventoryItemId", d.inventoryItemGid())
                .put("locationId", locationGid);
            // One-shot batch write-off — no meaningful prior-read baseline to assert per
            // item in this call shape; explicitly opts out of the compare-and-swap check
            // (Shopify's documented null-opt-out), same as a never-activated item elsewhere.
            change.putNull("changeFromQuantity");
            changes.add(change);
        }

        ObjectNode input = mapper.createObjectNode()
            .put("reason", "shrinkage")
            .put("name", "available")
            .put("referenceDocumentUri", referenceDocumentUri);
        input.set("changes", changes);
        ObjectNode vars = mapper.createObjectNode();
        vars.set("input", input);
        vars.put("idempotencyKey", idempotencyKey);

        String url = "https://" + shopDomain + "/admin/api/" + apiVersion + "/graphql.json";
        ObjectNode body = mapper.createObjectNode()
            .put("query", STOCK_TAKE_WRITE_OFF_MUTATION).set("variables", vars);

        JsonNode response;
        try {
            response = restClient.post()
                .uri(url)
                .header("X-Shopify-Access-Token", token)
                .header("Content-Type", "application/json")
                .body(body)
                .retrieve()
                .body(JsonNode.class);
        } catch (HttpClientErrorException e) {
            throw new ShopifyException(
                "Stock-take write-off HTTP " + e.getStatusCode().value()
                + " for " + shopDomain + ": " + e.getResponseBodyAsString(), e);
        } catch (HttpServerErrorException e) {
            // 5xx-with-a-response is still DEFINITIVE ("request rejected"), not ambiguous —
            // Shopify's edge responded. Ambiguous is reserved for no response at all (below).
            throw new ShopifyException(
                "Stock-take write-off HTTP " + e.getStatusCode().value() + " for " + shopDomain, e);
        } catch (ResourceAccessException e) {
            // No response reached this process (connect/read timeout, connection reset) —
            // genuinely unknown whether Shopify applied the decrement.
            throw new ShopifyAmbiguousException(
                "Stock-take write-off: no confirmed response from " + shopDomain, e);
        }

        if (response == null) {
            throw new ShopifyAmbiguousException(
                "Stock-take write-off: null response body from " + shopDomain);
        }

        JsonNode errors = response.get("errors");
        if (errors != null && errors.isArray() && errors.size() > 0) {
            // Includes THROTTLED — still a definitive "not applied" signal (Shopify explicitly
            // rejected this attempt). No inline wait-and-resend loop: the caller (job) owns
            // the retry decision, keeping "one call, one outcome" literally true here.
            String code = errors.get(0).path("extensions").path("code").asText("");
            throw new ShopifyException("Stock-take write-off GraphQL error"
                + (code.isBlank() ? "" : " (" + code + ")") + ": "
                + errors.get(0).path("message").asText());
        }

        JsonNode data = response.get("data");
        if (data == null) {
            throw new ShopifyAmbiguousException(
                "Stock-take write-off: response had no data field from " + shopDomain);
        }
        JsonNode userErrors = data.path("inventoryAdjustQuantities").path("userErrors");
        if (userErrors.isArray() && !userErrors.isEmpty()) {
            String msg = userErrors.get(0).path("message").asText("unknown error");
            throw new ShopifyException("Stock-take write-off failed: " + msg);
        }
    }

    private static final String TRANSFER_OUT_MUTATION = """
            mutation TransferOut($input: InventoryAdjustQuantitiesInput!, $idempotencyKey: String!) {
              inventoryAdjustQuantities(input: $input) @idempotent(key: $idempotencyKey) {
                inventoryAdjustmentGroup { createdAt }
                userErrors { field message code }
              }
            }
            """;

    /**
     * Issue 2 — the fifth named decrement (transfer send in 'remove' mode). Deliberately
     * self-contained — see {@link #pushStockTakeWriteOff}'s javadoc for why this does not call the
     * shared executeGraphQL() helper (its silent retry on connection/read timeout would defeat
     * single-attempt-outcome classification). No code is shared with any other decrement method.
     */
    @Override
    public void pushTransferOut(String shopDomain, String token, List<InventoryDelta> deltas,
                                String locationGid, String referenceDocumentUri, String idempotencyKey) {
        if (deltas == null || deltas.isEmpty()) {
            throw new IllegalArgumentException("pushTransferOut requires at least one delta");
        }
        for (InventoryDelta d : deltas) {
            if (d.negativeDelta() >= 0) {
                throw new IllegalArgumentException(
                    "pushTransferOut requires a negative delta per variant; got "
                    + d.negativeDelta() + " for " + d.inventoryItemGid());
            }
        }

        ArrayNode changes = mapper.createArrayNode();
        for (InventoryDelta d : deltas) {
            ObjectNode change = mapper.createObjectNode()
                .put("delta", d.negativeDelta())
                .put("inventoryItemId", d.inventoryItemGid())
                .put("locationId", locationGid);
            change.putNull("changeFromQuantity");
            changes.add(change);
        }
        ObjectNode input = mapper.createObjectNode()
            .put("reason", "movement_created")
            .put("name", "available")
            .put("referenceDocumentUri", referenceDocumentUri);
        input.set("changes", changes);
        ObjectNode vars = mapper.createObjectNode();
        vars.set("input", input);
        vars.put("idempotencyKey", idempotencyKey);

        String url = "https://" + shopDomain + "/admin/api/" + apiVersion + "/graphql.json";
        ObjectNode body = mapper.createObjectNode()
            .put("query", TRANSFER_OUT_MUTATION).set("variables", vars);

        JsonNode response;
        try {
            response = restClient.post()
                .uri(url)
                .header("X-Shopify-Access-Token", token)
                .header("Content-Type", "application/json")
                .body(body)
                .retrieve()
                .body(JsonNode.class);
        } catch (HttpClientErrorException e) {
            throw new ShopifyException(
                "Transfer out HTTP " + e.getStatusCode().value()
                + " for " + shopDomain + ": " + e.getResponseBodyAsString(), e);
        } catch (HttpServerErrorException e) {
            // Stricter than the stock-take push (approved 2026-10-09): a 5xx does not prove nothing
            // was applied — AMBIGUOUS, never re-sent automatically.
            throw new ShopifyAmbiguousException(
                "Transfer out HTTP " + e.getStatusCode().value() + " from " + shopDomain + " — not confirmed", e);
        } catch (ResourceAccessException e) {
            // Timeout, connection refused / reset — genuinely unknown.
            throw new ShopifyAmbiguousException(
                "Transfer out: no confirmed response from " + shopDomain, e);
        } catch (RestClientException e) {
            // Anything else the client couldn't classify (unreadable body, unknown status) — unknown.
            throw new ShopifyAmbiguousException(
                "Transfer out: unclassifiable response from " + shopDomain + ": " + e.getMessage(), e);
        }
        if (response == null) {
            throw new ShopifyAmbiguousException("Transfer out: null response body from " + shopDomain);
        }
        JsonNode errors = response.get("errors");
        if (errors != null && errors.isArray() && errors.size() > 0) {
            // THROTTLED-only with no data: Shopify did not execute the request — DEFINITE (approved
            // 2026-10-09), the sweep may re-send within its attempt limit.
            boolean onlyThrottled = true;
            for (JsonNode err : errors) {
                if (!"THROTTLED".equals(err.path("extensions").path("code").asText(""))) { onlyThrottled = false; break; }
            }
            JsonNode throttledData = response.get("data");
            if (onlyThrottled && (throttledData == null || throttledData.isNull())) {
                throw new ShopifyException("Transfer out GraphQL error (THROTTLED): not executed by Shopify");
            }
            // Any other top-level GraphQL error (or THROTTLED mixed with another error / with data) is
            // neither a 4xx nor a userError — AMBIGUOUS: a person checks Shopify, nothing re-sends.
            String code = errors.get(0).path("extensions").path("code").asText("");
            throw new ShopifyAmbiguousException("Transfer out GraphQL error"
                + (code.isBlank() ? "" : " (" + code + ")") + ": "
                + errors.get(0).path("message").asText() + " — not confirmed");
        }
        JsonNode data = response.get("data");
        if (data == null) {
            throw new ShopifyAmbiguousException("Transfer out: response had no data field from " + shopDomain);
        }
        JsonNode userErrors = data.path("inventoryAdjustQuantities").path("userErrors");
        if (userErrors.isArray() && !userErrors.isEmpty()) {
            String msg = userErrors.get(0).path("message").asText("unknown error");
            throw new ShopifyException("Transfer out failed: " + msg);
        }
    }

    private static final String PLAN_HOLD_MUTATION = """
            mutation PlanHold($input: InventoryAdjustQuantitiesInput!, $idempotencyKey: String!) {
              inventoryAdjustQuantities(input: $input) @idempotent(key: $idempotencyKey) {
                inventoryAdjustmentGroup { createdAt }
                userErrors { field message code }
              }
            }
            """;

    /**
     * Kashier S7b — the tenth named decrement (plan hold). Deliberately self-contained, like {@link #pushTransferOut}:
     * no executeGraphQL() (its Resilience4j retry would silently re-send a timed-out −N), exactly one HTTP attempt,
     * classified exactly like pushTransferOut. No code is shared with any other decrement method.
     */
    @Override
    public void pushPlanHold(String shopDomain, String token, List<InventoryDelta> deltas,
                             String locationGid, String referenceDocumentUri, String idempotencyKey) {
        if (deltas == null || deltas.isEmpty()) {
            throw new IllegalArgumentException("pushPlanHold requires at least one delta");
        }
        for (InventoryDelta d : deltas) {
            if (d.negativeDelta() >= 0) {
                throw new IllegalArgumentException(
                    "pushPlanHold requires a negative delta per variant; got "
                    + d.negativeDelta() + " for " + d.inventoryItemGid());
            }
        }

        ArrayNode changes = mapper.createArrayNode();
        for (InventoryDelta d : deltas) {
            ObjectNode change = mapper.createObjectNode()
                .put("delta", d.negativeDelta())
                .put("inventoryItemId", d.inventoryItemGid())
                .put("locationId", locationGid);
            change.putNull("changeFromQuantity");
            changes.add(change);
        }
        ObjectNode input = mapper.createObjectNode()
            .put("reason", "correction")
            .put("name", "available")
            .put("referenceDocumentUri", referenceDocumentUri);
        input.set("changes", changes);
        ObjectNode vars = mapper.createObjectNode();
        vars.set("input", input);
        vars.put("idempotencyKey", idempotencyKey);

        String url = "https://" + shopDomain + "/admin/api/" + apiVersion + "/graphql.json";
        ObjectNode body = mapper.createObjectNode()
            .put("query", PLAN_HOLD_MUTATION).set("variables", vars);

        JsonNode response;
        try {
            response = restClient.post()
                .uri(url)
                .header("X-Shopify-Access-Token", token)
                .header("Content-Type", "application/json")
                .body(body)
                .retrieve()
                .body(JsonNode.class);
        } catch (HttpClientErrorException e) {
            throw new ShopifyException(
                "Plan hold HTTP " + e.getStatusCode().value() + " for " + shopDomain, e);
        } catch (HttpServerErrorException e) {
            // A 5xx does not prove nothing was applied — AMBIGUOUS, never re-sent automatically.
            throw new ShopifyAmbiguousException(
                "Plan hold HTTP " + e.getStatusCode().value() + " from " + shopDomain + " — not confirmed", e);
        } catch (ResourceAccessException e) {
            throw new ShopifyAmbiguousException("Plan hold: no confirmed response from " + shopDomain, e);
        } catch (RestClientException e) {
            throw new ShopifyAmbiguousException(
                "Plan hold: unclassifiable response from " + shopDomain + ": " + e.getMessage(), e);
        }
        if (response == null) {
            throw new ShopifyAmbiguousException("Plan hold: null response body from " + shopDomain);
        }
        JsonNode errors = response.get("errors");
        if (errors != null && errors.isArray() && errors.size() > 0) {
            boolean onlyThrottled = true;
            for (JsonNode err : errors) {
                if (!"THROTTLED".equals(err.path("extensions").path("code").asText(""))) { onlyThrottled = false; break; }
            }
            JsonNode throttledData = response.get("data");
            if (onlyThrottled && (throttledData == null || throttledData.isNull())) {
                throw new ShopifyException("Plan hold GraphQL error (THROTTLED): not executed by Shopify");
            }
            String code = errors.get(0).path("extensions").path("code").asText("");
            throw new ShopifyAmbiguousException("Plan hold GraphQL error"
                + (code.isBlank() ? "" : " (" + code + ")") + ": "
                + errors.get(0).path("message").asText() + " — not confirmed");
        }
        JsonNode data = response.get("data");
        if (data == null) {
            throw new ShopifyAmbiguousException("Plan hold: response had no data field from " + shopDomain);
        }
        JsonNode userErrors = data.path("inventoryAdjustQuantities").path("userErrors");
        if (userErrors.isArray() && !userErrors.isEmpty()) {
            String msg = userErrors.get(0).path("message").asText("unknown error");
            throw new ShopifyException("Plan hold failed: " + msg);
        }
    }

    private static final String PIECE_WRITE_OFF_MUTATION = """
            mutation PieceWriteOff($input: InventoryAdjustQuantitiesInput!, $idempotencyKey: String!) {
              inventoryAdjustQuantities(input: $input) @idempotent(key: $idempotencyKey) {
                inventoryAdjustmentGroup { createdAt }
                userErrors { field message code }
              }
            }
            """;

    /**
     * D1 (2026-10-10) — the sixth named decrement. Deliberately self-contained, like
     * {@link #pushTransferOut}: no executeGraphQL() (its Resilience4j retry would silently re-send a
     * timed-out −1), exactly one HTTP attempt, classified exactly like pushTransferOut.
     */
    @Override
    public void pushPieceWriteOff(String shopDomain, String token, String inventoryItemGid,
                                  String locationGid, int negativeDelta, String referenceDocumentUri,
                                  String idempotencyKey) {
        if (negativeDelta >= 0) {
            throw new IllegalArgumentException("pushPieceWriteOff requires a negative delta; got " + negativeDelta);
        }
        ObjectNode change = mapper.createObjectNode()
            .put("delta", negativeDelta)
            .put("inventoryItemId", inventoryItemGid)
            .put("locationId", locationGid);
        change.putNull("changeFromQuantity");
        ObjectNode input = mapper.createObjectNode()
            .put("reason", "shrinkage")
            .put("name", "available")
            .put("referenceDocumentUri", referenceDocumentUri);
        input.set("changes", mapper.createArrayNode().add(change));
        ObjectNode vars = mapper.createObjectNode();
        vars.set("input", input);
        vars.put("idempotencyKey", idempotencyKey);

        String url = "https://" + shopDomain + "/admin/api/" + apiVersion + "/graphql.json";
        ObjectNode body = mapper.createObjectNode()
            .put("query", PIECE_WRITE_OFF_MUTATION).set("variables", vars);

        JsonNode response;
        try {
            response = restClient.post()
                .uri(url)
                .header("X-Shopify-Access-Token", token)
                .header("Content-Type", "application/json")
                .body(body)
                .retrieve()
                .body(JsonNode.class);
        } catch (HttpClientErrorException e) {
            throw new ShopifyException(
                "Piece write-off HTTP " + e.getStatusCode().value()
                + " for " + shopDomain + ": " + e.getResponseBodyAsString(), e);
        } catch (HttpServerErrorException e) {
            throw new ShopifyAmbiguousException(
                "Piece write-off HTTP " + e.getStatusCode().value() + " from " + shopDomain + " — not confirmed", e);
        } catch (ResourceAccessException e) {
            throw new ShopifyAmbiguousException("Piece write-off: no confirmed response from " + shopDomain, e);
        } catch (RestClientException e) {
            throw new ShopifyAmbiguousException(
                "Piece write-off: unclassifiable response from " + shopDomain + ": " + e.getMessage(), e);
        }
        if (response == null) {
            throw new ShopifyAmbiguousException("Piece write-off: null response body from " + shopDomain);
        }
        JsonNode errors = response.get("errors");
        if (errors != null && errors.isArray() && errors.size() > 0) {
            boolean onlyThrottled = true;
            for (JsonNode err : errors) {
                if (!"THROTTLED".equals(err.path("extensions").path("code").asText(""))) { onlyThrottled = false; break; }
            }
            JsonNode throttledData = response.get("data");
            if (onlyThrottled && (throttledData == null || throttledData.isNull())) {
                throw new ShopifyException("Piece write-off GraphQL error (THROTTLED): not executed by Shopify");
            }
            String code = errors.get(0).path("extensions").path("code").asText("");
            throw new ShopifyAmbiguousException("Piece write-off GraphQL error"
                + (code.isBlank() ? "" : " (" + code + ")") + ": "
                + errors.get(0).path("message").asText() + " — not confirmed");
        }
        JsonNode data = response.get("data");
        if (data == null) {
            throw new ShopifyAmbiguousException("Piece write-off: response had no data field from " + shopDomain);
        }
        JsonNode userErrors = data.path("inventoryAdjustQuantities").path("userErrors");
        if (userErrors.isArray() && !userErrors.isEmpty()) {
            throw new ShopifyException("Piece write-off failed: " + userErrors.get(0).path("message").asText("unknown error"));
        }
    }

    private static final String PIECE_SOLD_MUTATION = """
            mutation PieceSold($input: InventoryAdjustQuantitiesInput!, $idempotencyKey: String!) {
              inventoryAdjustQuantities(input: $input) @idempotent(key: $idempotencyKey) {
                inventoryAdjustmentGroup { createdAt }
                userErrors { field message code }
              }
            }
            """;

    /**
     * C1 (2026-10-25) — the seventh named decrement (Lookup "Sold"). Deliberately self-contained, like
     * {@link #pushPieceWriteOff}: no executeGraphQL() (its Resilience4j retry would silently re-send a
     * timed-out −1), exactly one HTTP attempt, classified exactly like pushPieceWriteOff / pushTransferOut.
     * Reason "correction" (a valid inventoryAdjustQuantities reason on 2026-04 — the +1 path sends it too).
     */
    @Override
    public void pushPieceSold(String shopDomain, String token, String inventoryItemGid,
                              String locationGid, int negativeDelta, String referenceDocumentUri,
                              String idempotencyKey) {
        if (negativeDelta >= 0) {
            throw new IllegalArgumentException("pushPieceSold requires a negative delta; got " + negativeDelta);
        }
        ObjectNode change = mapper.createObjectNode()
            .put("delta", negativeDelta)
            .put("inventoryItemId", inventoryItemGid)
            .put("locationId", locationGid);
        change.putNull("changeFromQuantity");
        ObjectNode input = mapper.createObjectNode()
            .put("reason", "correction")
            .put("name", "available")
            .put("referenceDocumentUri", referenceDocumentUri);
        input.set("changes", mapper.createArrayNode().add(change));
        ObjectNode vars = mapper.createObjectNode();
        vars.set("input", input);
        vars.put("idempotencyKey", idempotencyKey);

        String url = "https://" + shopDomain + "/admin/api/" + apiVersion + "/graphql.json";
        ObjectNode body = mapper.createObjectNode()
            .put("query", PIECE_SOLD_MUTATION).set("variables", vars);

        JsonNode response;
        try {
            response = restClient.post()
                .uri(url)
                .header("X-Shopify-Access-Token", token)
                .header("Content-Type", "application/json")
                .body(body)
                .retrieve()
                .body(JsonNode.class);
        } catch (HttpClientErrorException e) {
            throw new ShopifyException(
                "Piece sold HTTP " + e.getStatusCode().value()
                + " for " + shopDomain + ": " + e.getResponseBodyAsString(), e);
        } catch (HttpServerErrorException e) {
            throw new ShopifyAmbiguousException(
                "Piece sold HTTP " + e.getStatusCode().value() + " from " + shopDomain + " — not confirmed", e);
        } catch (ResourceAccessException e) {
            throw new ShopifyAmbiguousException("Piece sold: no confirmed response from " + shopDomain, e);
        } catch (RestClientException e) {
            throw new ShopifyAmbiguousException(
                "Piece sold: unclassifiable response from " + shopDomain + ": " + e.getMessage(), e);
        }
        if (response == null) {
            throw new ShopifyAmbiguousException("Piece sold: null response body from " + shopDomain);
        }
        JsonNode errors = response.get("errors");
        if (errors != null && errors.isArray() && errors.size() > 0) {
            boolean onlyThrottled = true;
            for (JsonNode err : errors) {
                if (!"THROTTLED".equals(err.path("extensions").path("code").asText(""))) { onlyThrottled = false; break; }
            }
            JsonNode throttledData = response.get("data");
            if (onlyThrottled && (throttledData == null || throttledData.isNull())) {
                throw new ShopifyException("Piece sold GraphQL error (THROTTLED): not executed by Shopify");
            }
            String code = errors.get(0).path("extensions").path("code").asText("");
            throw new ShopifyAmbiguousException("Piece sold GraphQL error"
                + (code.isBlank() ? "" : " (" + code + ")") + ": "
                + errors.get(0).path("message").asText() + " — not confirmed");
        }
        JsonNode data = response.get("data");
        if (data == null) {
            throw new ShopifyAmbiguousException("Piece sold: response had no data field from " + shopDomain);
        }
        JsonNode userErrors = data.path("inventoryAdjustQuantities").path("userErrors");
        if (userErrors.isArray() && !userErrors.isEmpty()) {
            throw new ShopifyException("Piece sold failed: " + userErrors.get(0).path("message").asText("unknown error"));
        }
    }

    private static final String VOID_CORRECTION_MUTATION = """
            mutation VoidCorrection($input: InventoryAdjustQuantitiesInput!, $idempotencyKey: String!) {
              inventoryAdjustQuantities(input: $input) @idempotent(key: $idempotencyKey) {
                inventoryAdjustmentGroup { createdAt }
                userErrors { field message code }
              }
            }
            """;

    /**
     * FR-13.x. Deliberately self-contained — see {@link #pushStockTakeWriteOff}'s javadoc for
     * why this does not call the shared executeGraphQL() helper (its silent 3x retry on
     * connection/read timeout would defeat single-attempt-outcome classification here). No
     * code is shared with pushStockTakeWriteOff or pushHoldEnter — three separate methods,
     * three separate call sites, no general-purpose decrement helper (CLAUDE.md invariant).
     */
    @Override
    public void pushVoidCorrection(String shopDomain, String token, String inventoryItemGid,
                                    String locationGid, int negativeDelta, String referenceDocumentUri,
                                    String idempotencyKey) {
        if (negativeDelta >= 0) {
            throw new IllegalArgumentException(
                "pushVoidCorrection requires a negative delta; got " + negativeDelta);
        }

        ObjectNode change = mapper.createObjectNode()
            .put("delta", negativeDelta)
            .put("inventoryItemId", inventoryItemGid)
            .put("locationId", locationGid);
        // One-shot single-piece write-off — no meaningful prior-read baseline to assert;
        // explicitly opts out of the compare-and-swap check (Shopify's documented null-opt-out).
        change.putNull("changeFromQuantity");

        ObjectNode input = mapper.createObjectNode()
            .put("reason", "other")
            .put("name", "available")
            .put("referenceDocumentUri", referenceDocumentUri);
        input.set("changes", mapper.createArrayNode().add(change));
        ObjectNode vars = mapper.createObjectNode();
        vars.set("input", input);
        vars.put("idempotencyKey", idempotencyKey);

        String url = "https://" + shopDomain + "/admin/api/" + apiVersion + "/graphql.json";
        ObjectNode body = mapper.createObjectNode()
            .put("query", VOID_CORRECTION_MUTATION).set("variables", vars);

        JsonNode response;
        try {
            response = restClient.post()
                .uri(url)
                .header("X-Shopify-Access-Token", token)
                .header("Content-Type", "application/json")
                .body(body)
                .retrieve()
                .body(JsonNode.class);
        } catch (HttpClientErrorException e) {
            throw new ShopifyException(
                "Void correction HTTP " + e.getStatusCode().value()
                + " for " + shopDomain + ": " + e.getResponseBodyAsString(), e);
        } catch (HttpServerErrorException e) {
            // 2026-10-10 (D7, same as pushTransferOut): a 5xx does not prove nothing was applied —
            // AMBIGUOUS, never re-sent.
            throw new ShopifyAmbiguousException(
                "Void correction HTTP " + e.getStatusCode().value() + " from " + shopDomain + " — not confirmed", e);
        } catch (ResourceAccessException e) {
            throw new ShopifyAmbiguousException(
                "Void correction: no confirmed response from " + shopDomain, e);
        } catch (RestClientException e) {
            throw new ShopifyAmbiguousException(
                "Void correction: unclassifiable response from " + shopDomain + ": " + e.getMessage(), e);
        }

        if (response == null) {
            throw new ShopifyAmbiguousException(
                "Void correction: null response body from " + shopDomain);
        }

        JsonNode errors = response.get("errors");
        if (errors != null && errors.isArray() && errors.size() > 0) {
            // THROTTLED-only with no data: Shopify did not execute it — definite. Any other top-level
            // GraphQL error is neither a 4xx nor a userError — AMBIGUOUS (D7, same as pushTransferOut).
            boolean onlyThrottled = true;
            for (JsonNode err : errors) {
                if (!"THROTTLED".equals(err.path("extensions").path("code").asText(""))) { onlyThrottled = false; break; }
            }
            JsonNode throttledData = response.get("data");
            if (onlyThrottled && (throttledData == null || throttledData.isNull())) {
                throw new ShopifyException("Void correction GraphQL error (THROTTLED): not executed by Shopify");
            }
            String code = errors.get(0).path("extensions").path("code").asText("");
            throw new ShopifyAmbiguousException("Void correction GraphQL error"
                + (code.isBlank() ? "" : " (" + code + ")") + ": "
                + errors.get(0).path("message").asText() + " — not confirmed");
        }

        JsonNode data = response.get("data");
        if (data == null) {
            throw new ShopifyAmbiguousException(
                "Void correction: response had no data field from " + shopDomain);
        }
        JsonNode userErrors = data.path("inventoryAdjustQuantities").path("userErrors");
        if (userErrors.isArray() && !userErrors.isEmpty()) {
            String msg = userErrors.get(0).path("message").asText("unknown error");
            throw new ShopifyException("Void correction failed: " + msg);
        }
    }

    private static final String HOLD_ENTER_MUTATION = """
            mutation HoldEnter($input: InventoryAdjustQuantitiesInput!, $idempotencyKey: String!) {
              inventoryAdjustQuantities(input: $input) @idempotent(key: $idempotencyKey) {
                inventoryAdjustmentGroup { createdAt }
                userErrors { field message code }
              }
            }
            """;

    /**
     * FR-13.x. Deliberately self-contained — see {@link #pushStockTakeWriteOff}'s javadoc for
     * why this does not call the shared executeGraphQL() helper. No code is shared with
     * pushStockTakeWriteOff or pushVoidCorrection — three separate methods, three separate
     * call sites, no general-purpose decrement helper (CLAUDE.md invariant).
     */
    @Override
    public void pushHoldEnter(String shopDomain, String token, String inventoryItemGid,
                               String locationGid, int negativeDelta, String referenceDocumentUri,
                               String idempotencyKey) {
        if (negativeDelta >= 0) {
            throw new IllegalArgumentException(
                "pushHoldEnter requires a negative delta; got " + negativeDelta);
        }

        ObjectNode change = mapper.createObjectNode()
            .put("delta", negativeDelta)
            .put("inventoryItemId", inventoryItemGid)
            .put("locationId", locationGid);
        change.putNull("changeFromQuantity");

        ObjectNode input = mapper.createObjectNode()
            .put("reason", "other")
            .put("name", "available")
            .put("referenceDocumentUri", referenceDocumentUri);
        input.set("changes", mapper.createArrayNode().add(change));
        ObjectNode vars = mapper.createObjectNode();
        vars.set("input", input);
        vars.put("idempotencyKey", idempotencyKey);

        String url = "https://" + shopDomain + "/admin/api/" + apiVersion + "/graphql.json";
        ObjectNode body = mapper.createObjectNode()
            .put("query", HOLD_ENTER_MUTATION).set("variables", vars);

        JsonNode response;
        try {
            response = restClient.post()
                .uri(url)
                .header("X-Shopify-Access-Token", token)
                .header("Content-Type", "application/json")
                .body(body)
                .retrieve()
                .body(JsonNode.class);
        } catch (HttpClientErrorException e) {
            throw new ShopifyException(
                "Hold enter HTTP " + e.getStatusCode().value()
                + " for " + shopDomain + ": " + e.getResponseBodyAsString(), e);
        } catch (HttpServerErrorException e) {
            // 2026-10-10 (D7, same as pushTransferOut): a 5xx does not prove nothing was applied —
            // AMBIGUOUS, never re-sent.
            throw new ShopifyAmbiguousException(
                "Hold enter HTTP " + e.getStatusCode().value() + " from " + shopDomain + " — not confirmed", e);
        } catch (ResourceAccessException e) {
            throw new ShopifyAmbiguousException(
                "Hold enter: no confirmed response from " + shopDomain, e);
        } catch (RestClientException e) {
            throw new ShopifyAmbiguousException(
                "Hold enter: unclassifiable response from " + shopDomain + ": " + e.getMessage(), e);
        }

        if (response == null) {
            throw new ShopifyAmbiguousException(
                "Hold enter: null response body from " + shopDomain);
        }

        JsonNode errors = response.get("errors");
        if (errors != null && errors.isArray() && errors.size() > 0) {
            // THROTTLED-only with no data: Shopify did not execute it — definite. Any other top-level
            // GraphQL error is neither a 4xx nor a userError — AMBIGUOUS (D7, same as pushTransferOut).
            boolean onlyThrottled = true;
            for (JsonNode err : errors) {
                if (!"THROTTLED".equals(err.path("extensions").path("code").asText(""))) { onlyThrottled = false; break; }
            }
            JsonNode throttledData = response.get("data");
            if (onlyThrottled && (throttledData == null || throttledData.isNull())) {
                throw new ShopifyException("Hold enter GraphQL error (THROTTLED): not executed by Shopify");
            }
            String code = errors.get(0).path("extensions").path("code").asText("");
            throw new ShopifyAmbiguousException("Hold enter GraphQL error"
                + (code.isBlank() ? "" : " (" + code + ")") + ": "
                + errors.get(0).path("message").asText() + " — not confirmed");
        }

        JsonNode data = response.get("data");
        if (data == null) {
            throw new ShopifyAmbiguousException(
                "Hold enter: response had no data field from " + shopDomain);
        }
        JsonNode userErrors = data.path("inventoryAdjustQuantities").path("userErrors");
        if (userErrors.isArray() && !userErrors.isEmpty()) {
            String msg = userErrors.get(0).path("message").asText("unknown error");
            throw new ShopifyException("Hold enter failed: " + msg);
        }
    }

    private static final String EXCHANGE_DISPATCH_MUTATION = """
            mutation ExchangeDispatch($input: InventoryAdjustQuantitiesInput!, $idempotencyKey: String!) {
              inventoryAdjustQuantities(input: $input) @idempotent(key: $idempotencyKey) {
                inventoryAdjustmentGroup { createdAt }
                userErrors { field message code }
              }
            }
            """;

    /**
     * Step 5a. Deliberately self-contained — see {@link #pushStockTakeWriteOff}'s javadoc for
     * why this does not call the shared executeGraphQL() helper (its silent 3x retry would
     * defeat single-attempt outcome classification). No code is shared with
     * pushStockTakeWriteOff, pushVoidCorrection or pushHoldEnter — four separate methods, four
     * separate call sites, no general-purpose decrement helper (CLAUDE.md invariant).
     */
    @Override
    public void pushExchangeDispatch(String shopDomain, String token, String inventoryItemGid,
                                      String locationGid, int negativeDelta, String referenceDocumentUri,
                                      String idempotencyKey) {
        if (negativeDelta >= 0) {
            throw new IllegalArgumentException(
                "pushExchangeDispatch requires a negative delta; got " + negativeDelta);
        }

        ObjectNode change = mapper.createObjectNode()
            .put("delta", negativeDelta)
            .put("inventoryItemId", inventoryItemGid)
            .put("locationId", locationGid);
        // One-shot single-piece decrement — no meaningful prior-read baseline to assert;
        // explicitly opts out of the compare-and-swap check (Shopify's documented null-opt-out).
        change.putNull("changeFromQuantity");

        ObjectNode input = mapper.createObjectNode()
            .put("reason", "other")
            .put("name", "available")
            .put("referenceDocumentUri", referenceDocumentUri);
        input.set("changes", mapper.createArrayNode().add(change));
        ObjectNode vars = mapper.createObjectNode();
        vars.set("input", input);
        vars.put("idempotencyKey", idempotencyKey);

        String url = "https://" + shopDomain + "/admin/api/" + apiVersion + "/graphql.json";
        ObjectNode body = mapper.createObjectNode()
            .put("query", EXCHANGE_DISPATCH_MUTATION).set("variables", vars);

        JsonNode response;
        try {
            response = restClient.post()
                .uri(url)
                .header("X-Shopify-Access-Token", token)
                .header("Content-Type", "application/json")
                .body(body)
                .retrieve()
                .body(JsonNode.class);
        } catch (HttpClientErrorException e) {
            throw new ShopifyException(
                "Exchange dispatch HTTP " + e.getStatusCode().value()
                + " for " + shopDomain + ": " + e.getResponseBodyAsString(), e);
        } catch (HttpServerErrorException e) {
            // P1 Fix 7 (2026-11-08): classified like pushTransferOut — a 5xx may have been processed.
            throw new ShopifyAmbiguousException(
                "Exchange dispatch HTTP " + e.getStatusCode().value() + " from " + shopDomain + " — not confirmed", e);
        } catch (ResourceAccessException e) {
            throw new ShopifyAmbiguousException(
                "Exchange dispatch: no confirmed response from " + shopDomain, e);
        } catch (RestClientException e) {
            throw new ShopifyAmbiguousException(
                "Exchange dispatch: unclassifiable response from " + shopDomain + ": " + e.getMessage(), e);
        }

        if (response == null) {
            throw new ShopifyAmbiguousException(
                "Exchange dispatch: null response body from " + shopDomain);
        }

        // Definite ONLY when every top-level error is THROTTLED and there is no data (Shopify didn't run it);
        // any other top-level error may have been executed → ambiguous (failed_ambiguous, never re-sent).
        JsonNode errors = response.get("errors");
        if (errors != null && errors.isArray() && errors.size() > 0) {
            boolean onlyThrottled = true;
            for (JsonNode err : errors) {
                if (!"THROTTLED".equals(err.path("extensions").path("code").asText(""))) { onlyThrottled = false; break; }
            }
            JsonNode throttledData = response.get("data");
            if (onlyThrottled && (throttledData == null || throttledData.isNull())) {
                throw new ShopifyException("Exchange dispatch GraphQL error (THROTTLED): not executed by Shopify");
            }
            String code = errors.get(0).path("extensions").path("code").asText("");
            throw new ShopifyAmbiguousException("Exchange dispatch GraphQL error"
                + (code.isBlank() ? "" : " (" + code + ")") + ": "
                + errors.get(0).path("message").asText() + " — not confirmed");
        }

        JsonNode data = response.get("data");
        if (data == null || data.isNull()) {
            throw new ShopifyAmbiguousException(
                "Exchange dispatch: response had no data field from " + shopDomain);
        }
        JsonNode userErrors = data.path("inventoryAdjustQuantities").path("userErrors");
        if (userErrors.isArray() && !userErrors.isEmpty()) {
            String msg = userErrors.get(0).path("message").asText("unknown error");
            throw new ShopifyException("Exchange dispatch failed: " + msg);
        }
    }

    private static final String INVENTORY_LEVELS_QUERY = """
            query InventoryLevelsAtLocation($ids: [ID!]!, $locationId: ID!) {
              nodes(ids: $ids) {
                ... on InventoryItem {
                  id
                  inventoryLevel(locationId: $locationId) {
                    quantities(names: ["available"]) { name quantity }
                  }
                }
              }
            }
            """;

    @Override
    public List<InventoryLevel> fetchAvailableQuantities(String shopDomain, String token,
                                                          String locationGid, List<String> inventoryItemGids) {
        List<InventoryLevel> out = new ArrayList<>();
        // nodes(ids:) takes at most 250 ids (Shopify: every input array is capped at 250 —
        // https://shopify.dev/docs/api/usage/limits "Input limits"); one read per chunk.
        for (List<String> chunk : chunks(inventoryItemGids, MAX_INPUT_ARRAY)) {
            fetchAvailableQuantitiesChunk(shopDomain, token, locationGid, chunk, out);
        }
        return out;
    }

    private void fetchAvailableQuantitiesChunk(String shopDomain, String token, String locationGid,
                                               List<String> inventoryItemGids, List<InventoryLevel> out) {
        ObjectNode vars = mapper.createObjectNode();
        vars.set("ids", mapper.valueToTree(inventoryItemGids));
        vars.put("locationId", locationGid);

        JsonNode data = executeGraphQL(shopDomain, token, INVENTORY_LEVELS_QUERY, vars);
        JsonNode nodes = data.path("nodes");
        if (!nodes.isArray()) return;
        for (JsonNode node : nodes) {
            if (node.isNull() || node.isMissingNode()) continue;
            String itemGid = node.path("id").asText(null);
            if (itemGid == null) continue;
            int available = 0;
            JsonNode level = node.path("inventoryLevel");
            if (!level.isMissingNode() && !level.isNull()) {
                for (JsonNode q : level.path("quantities")) {
                    if ("available".equals(q.path("name").asText(""))) {
                        available = q.path("quantity").asInt(0);
                    }
                }
            }
            out.add(new InventoryLevel(itemGid, available));
        }
    }

    // ---- Main reconcile reads (V201, R1 — read only) ----------------------

    private static final String MAIN_QUANTITY_NAMES = "[\"on_hand\", \"available\", \"committed\", \"damaged\"]";

    private static final String MAIN_LEVELS_QUERY = """
            query MainLevels($ids: [ID!]!, $locationId: ID!) {
              nodes(ids: $ids) {
                ... on InventoryItem {
                  id
                  inventoryLevel(locationId: $locationId) {
                    quantities(names: %s) { name quantity }
                  }
                }
              }
            }
            """.formatted(MAIN_QUANTITY_NAMES);

    private static final String MAIN_LEVELS_PAGE_QUERY = """
            query MainLevelsPage($locationId: ID!, $after: String) {
              location(id: $locationId) {
                inventoryLevels(first: 250, after: $after) {
                  pageInfo { hasNextPage endCursor }
                  nodes {
                    item { id }
                    quantities(names: %s) { name quantity }
                  }
                }
              }
            }
            """.formatted(MAIN_QUANTITY_NAMES);

    @Override
    public List<MainLevel> fetchMainLevels(String shopDomain, String token, String locationGid,
                                           List<String> inventoryItemGids) {
        List<MainLevel> out = new ArrayList<>();
        for (List<String> chunk : chunks(inventoryItemGids, MAX_INPUT_ARRAY)) {
            ObjectNode vars = mapper.createObjectNode();
            vars.set("ids", mapper.valueToTree(chunk));
            vars.put("locationId", locationGid);
            JsonNode nodes = executeGraphQL(shopDomain, token, MAIN_LEVELS_QUERY, vars).path("nodes");
            if (!nodes.isArray()) continue;
            for (JsonNode node : nodes) {
                if (node == null || node.isNull() || node.isMissingNode()) continue;
                String itemGid = node.path("id").asText(null);
                if (itemGid == null) continue;
                out.add(mainLevel(itemGid, node.path("inventoryLevel")));
            }
        }
        return out;
    }

    @Override
    public MainLevelsPage fetchMainLevelsPage(String shopDomain, String token, String locationGid, String afterCursor) {
        ObjectNode vars = mapper.createObjectNode();
        vars.put("locationId", locationGid);
        if (afterCursor == null) vars.putNull("after"); else vars.put("after", afterCursor);
        JsonNode levels = executeGraphQL(shopDomain, token, MAIN_LEVELS_PAGE_QUERY, vars)
            .path("location").path("inventoryLevels");
        List<MainLevel> out = new ArrayList<>();
        for (JsonNode node : levels.path("nodes")) {
            String itemGid = node.path("item").path("id").asText(null);
            if (itemGid != null) out.add(mainLevel(itemGid, node));
        }
        JsonNode pageInfo = levels.path("pageInfo");
        String next = pageInfo.path("hasNextPage").asBoolean(false) ? pageInfo.path("endCursor").asText(null) : null;
        return new MainLevelsPage(out, next);
    }

    private static final String PART1_MAIN_DECREMENT_MUTATION = """
            mutation Part1MainDecrement($input: InventoryAdjustQuantitiesInput!, $idempotencyKey: String!) {
              inventoryAdjustQuantities(input: $input) @idempotent(key: $idempotencyKey) {
                inventoryAdjustmentGroup { createdAt }
                userErrors { field message code }
              }
            }
            """;

    /**
     * Main reconcile R2 — named write (8), Part 1. Deliberately self-contained, like {@link #pushPieceWriteOff}: no
     * executeGraphQL() (its Resilience4j retry would silently re-send a timed-out −N), exactly one HTTP attempt,
     * classified exactly like pushPieceWriteOff / pushTransferOut. Reason "correction".
     */
    @Override
    public void pushPart1MainDecrement(String shopDomain, String token, String inventoryItemGid, String locationGid,
                                       int negativeDelta, String referenceDocumentUri, String idempotencyKey) {
        if (negativeDelta >= 0) {
            throw new IllegalArgumentException("pushPart1MainDecrement requires a negative delta; got " + negativeDelta);
        }
        ObjectNode change = mapper.createObjectNode()
            .put("delta", negativeDelta)
            .put("inventoryItemId", inventoryItemGid)
            .put("locationId", locationGid);
        change.putNull("changeFromQuantity");
        ObjectNode input = mapper.createObjectNode()
            .put("reason", "correction")
            .put("name", "available")
            .put("referenceDocumentUri", referenceDocumentUri);
        input.set("changes", mapper.createArrayNode().add(change));
        ObjectNode vars = mapper.createObjectNode();
        vars.set("input", input);
        vars.put("idempotencyKey", idempotencyKey);

        String url = "https://" + shopDomain + "/admin/api/" + apiVersion + "/graphql.json";
        ObjectNode body = mapper.createObjectNode()
            .put("query", PART1_MAIN_DECREMENT_MUTATION).set("variables", vars);

        JsonNode response;
        try {
            response = restClient.post()
                .uri(url)
                .header("X-Shopify-Access-Token", token)
                .header("Content-Type", "application/json")
                .body(body)
                .retrieve()
                .body(JsonNode.class);
        } catch (HttpClientErrorException e) {
            throw new ShopifyException(
                "Part 1 decrement HTTP " + e.getStatusCode().value()
                + " for " + shopDomain + ": " + e.getResponseBodyAsString(), e);
        } catch (HttpServerErrorException e) {
            throw new ShopifyAmbiguousException(
                "Part 1 decrement HTTP " + e.getStatusCode().value() + " from " + shopDomain + " — not confirmed", e);
        } catch (ResourceAccessException e) {
            throw new ShopifyAmbiguousException("Part 1 decrement: no confirmed response from " + shopDomain, e);
        } catch (RestClientException e) {
            throw new ShopifyAmbiguousException(
                "Part 1 decrement: unclassifiable response from " + shopDomain + ": " + e.getMessage(), e);
        }
        if (response == null) {
            throw new ShopifyAmbiguousException("Part 1 decrement: null response body from " + shopDomain);
        }
        JsonNode errors = response.get("errors");
        if (errors != null && errors.isArray() && errors.size() > 0) {
            boolean onlyThrottled = true;
            for (JsonNode err : errors) {
                if (!"THROTTLED".equals(err.path("extensions").path("code").asText(""))) { onlyThrottled = false; break; }
            }
            JsonNode throttledData = response.get("data");
            if (onlyThrottled && (throttledData == null || throttledData.isNull())) {
                throw new ShopifyException("Part 1 decrement GraphQL error (THROTTLED): not executed by Shopify");
            }
            String code = errors.get(0).path("extensions").path("code").asText("");
            throw new ShopifyAmbiguousException("Part 1 decrement GraphQL error"
                + (code.isBlank() ? "" : " (" + code + ")") + ": "
                + errors.get(0).path("message").asText() + " — not confirmed");
        }
        JsonNode data = response.get("data");
        if (data == null) {
            throw new ShopifyAmbiguousException("Part 1 decrement: response had no data field from " + shopDomain);
        }
        JsonNode userErrors = data.path("inventoryAdjustQuantities").path("userErrors");
        if (userErrors.isArray() && !userErrors.isEmpty()) {
            throw new ShopifyException("Part 1 decrement failed: " + userErrors.get(0).path("message").asText("unknown error"));
        }
    }

    private static final String MAIN_RECONCILE_MUTATION = """
            mutation MainReconcile($input: InventoryAdjustQuantitiesInput!, $idempotencyKey: String!) {
              inventoryAdjustQuantities(input: $input) @idempotent(key: $idempotencyKey) {
                inventoryAdjustmentGroup { createdAt }
                userErrors { field message code }
              }
            }
            """;

    /**
     * Main reconcile R2 — named write (9). Self-contained, one HTTP attempt, classified like pushPieceWriteOff; a
     * userError with code CHANGE_FROM_QUANTITY_STALE is the compare-and-set refusing → ShopifyCasStaleException.
     */
    @Override
    public void pushMainReconcile(String shopDomain, String token, String inventoryItemGid, String locationGid,
                                  int delta, Integer changeFromQuantity, String referenceDocumentUri,
                                  String idempotencyKey) {
        if (delta == 0) throw new IllegalArgumentException("pushMainReconcile requires a non-zero delta");
        if (changeFromQuantity == null) {
            throw new IllegalArgumentException("pushMainReconcile requires changeFromQuantity (compare-and-set)");
        }
        ObjectNode change = mapper.createObjectNode()
            .put("delta", delta)
            .put("inventoryItemId", inventoryItemGid)
            .put("locationId", locationGid)
            .put("changeFromQuantity", changeFromQuantity.intValue());
        ObjectNode input = mapper.createObjectNode()
            .put("reason", "correction")
            .put("name", "available")
            .put("referenceDocumentUri", referenceDocumentUri);
        input.set("changes", mapper.createArrayNode().add(change));
        ObjectNode vars = mapper.createObjectNode();
        vars.set("input", input);
        vars.put("idempotencyKey", idempotencyKey);

        String url = "https://" + shopDomain + "/admin/api/" + apiVersion + "/graphql.json";
        ObjectNode body = mapper.createObjectNode()
            .put("query", MAIN_RECONCILE_MUTATION).set("variables", vars);

        JsonNode response;
        try {
            response = restClient.post()
                .uri(url)
                .header("X-Shopify-Access-Token", token)
                .header("Content-Type", "application/json")
                .body(body)
                .retrieve()
                .body(JsonNode.class);
        } catch (HttpClientErrorException e) {
            throw new ShopifyException(
                "Main reconcile HTTP " + e.getStatusCode().value()
                + " for " + shopDomain + ": " + e.getResponseBodyAsString(), e);
        } catch (HttpServerErrorException e) {
            throw new ShopifyAmbiguousException(
                "Main reconcile HTTP " + e.getStatusCode().value() + " from " + shopDomain + " — not confirmed", e);
        } catch (ResourceAccessException e) {
            throw new ShopifyAmbiguousException("Main reconcile: no confirmed response from " + shopDomain, e);
        } catch (RestClientException e) {
            throw new ShopifyAmbiguousException(
                "Main reconcile: unclassifiable response from " + shopDomain + ": " + e.getMessage(), e);
        }
        if (response == null) {
            throw new ShopifyAmbiguousException("Main reconcile: null response body from " + shopDomain);
        }
        JsonNode errors = response.get("errors");
        if (errors != null && errors.isArray() && errors.size() > 0) {
            boolean onlyThrottled = true;
            for (JsonNode err : errors) {
                if (!"THROTTLED".equals(err.path("extensions").path("code").asText(""))) { onlyThrottled = false; break; }
            }
            JsonNode throttledData = response.get("data");
            if (onlyThrottled && (throttledData == null || throttledData.isNull())) {
                throw new ShopifyException("Main reconcile GraphQL error (THROTTLED): not executed by Shopify");
            }
            String code = errors.get(0).path("extensions").path("code").asText("");
            throw new ShopifyAmbiguousException("Main reconcile GraphQL error"
                + (code.isBlank() ? "" : " (" + code + ")") + ": "
                + errors.get(0).path("message").asText() + " — not confirmed");
        }
        JsonNode data = response.get("data");
        if (data == null) {
            throw new ShopifyAmbiguousException("Main reconcile: response had no data field from " + shopDomain);
        }
        JsonNode userErrors = data.path("inventoryAdjustQuantities").path("userErrors");
        if (userErrors.isArray() && !userErrors.isEmpty()) {
            JsonNode first = userErrors.get(0);
            String msg = first.path("message").asText("unknown error");
            if ("CHANGE_FROM_QUANTITY_STALE".equals(first.path("code").asText(""))) {
                throw new ShopifyCasStaleException("Main reconcile: Shopify's quantity changed since the read: " + msg);
            }
            throw new ShopifyException("Main reconcile failed: " + msg);
        }
    }

    static MainLevel mainLevel(String itemGid, JsonNode level) {
        if (level == null || level.isMissingNode() || level.isNull()) return new MainLevel(itemGid, false, 0, 0, 0, 0);
        int onHand = 0, available = 0, committed = 0, damaged = 0;
        for (JsonNode q : level.path("quantities")) {
            int n = q.path("quantity").asInt(0);
            switch (q.path("name").asText("")) {
                case "on_hand"   -> onHand = n;
                case "available" -> available = n;
                case "committed" -> committed = n;
                case "damaged"   -> damaged = n;
                default -> { }
            }
        }
        return new MainLevel(itemGid, true, onHand, available, committed, damaged);
    }

    static <T> List<List<T>> chunks(List<T> items, int size) {
        List<List<T>> out = new ArrayList<>();
        for (int i = 0; i < items.size(); i += size) {
            out.add(items.subList(i, Math.min(items.size(), i + size)));
        }
        return out;
    }

    // ---- batch item-id resolution + batch activation (activation perf) -----

    private static final String VARIANT_INVENTORY_ITEMS_QUERY = """
            query VariantInventoryItems($ids: [ID!]!) {
              nodes(ids: $ids) {
                ... on ProductVariant { id inventoryItem { id } }
              }
            }
            """;

    @Override
    public Map<String, String> resolveInventoryItemIds(String shopDomain, String token, List<String> variantGids) {
        Map<String, String> out = new java.util.LinkedHashMap<>();
        for (List<String> chunk : chunks(variantGids, MAX_INPUT_ARRAY)) {
            ObjectNode vars = mapper.createObjectNode();
            vars.set("ids", mapper.valueToTree(chunk));
            JsonNode nodes = executeGraphQL(shopDomain, token, VARIANT_INVENTORY_ITEMS_QUERY, vars).path("nodes");
            for (JsonNode node : nodes) {
                if (node == null || node.isNull()) continue;
                String variantGid = node.path("id").asText(null);
                String itemGid = nullableText(node.path("inventoryItem"), "id");
                if (variantGid != null && itemGid != null) out.put(variantGid, itemGid);
            }
        }
        return out;
    }

    private static final String VARIANT_NODES_QUERY = """
            query VariantNodes($ids: [ID!]!) {
              nodes(ids: $ids) { id }
            }
            """;

    @Override
    public java.util.Set<String> missingVariantNodes(String shopDomain, String token, List<String> variantGids) {
        java.util.Set<String> missing = new java.util.LinkedHashSet<>();
        for (List<String> chunk : chunks(variantGids, MAX_INPUT_ARRAY)) {
            ObjectNode vars = mapper.createObjectNode();
            vars.set("ids", mapper.valueToTree(chunk));
            JsonNode nodes = executeGraphQL(shopDomain, token, VARIANT_NODES_QUERY, vars).path("nodes");
            // nodes(ids:) answers one entry per id, in order — null for an id Shopify doesn't have.
            if (!nodes.isArray() || nodes.size() != chunk.size()) {
                throw new ShopifyException("nodes(ids:) answered " + (nodes.isArray() ? nodes.size() : -1)
                    + " entries for " + chunk.size() + " ids");
            }
            for (int i = 0; i < chunk.size(); i++) {
                if (nodes.get(i) == null || nodes.get(i).isNull()) missing.add(chunk.get(i));
            }
        }
        return missing;
    }

    /**
     * N aliased inventoryActivate fields in one mutation document. Each alias has its own item
     * variable and its own @idempotent key variable; the location is shared. No quantity argument
     * (available / onHand) is ever part of the document — activation only creates the level at 0.
     */
    static String batchActivateMutation(int n) {
        StringBuilder sb = new StringBuilder("mutation BatchInventoryActivate($locationId: ID!");
        for (int i = 0; i < n; i++) sb.append(", $i").append(i).append(": ID!, $k").append(i).append(": String!");
        sb.append(") {\n");
        for (int i = 0; i < n; i++) {
            sb.append("  a").append(i).append(": inventoryActivate(inventoryItemId: $i").append(i)
              .append(", locationId: $locationId) @idempotent(key: $k").append(i).append(") {")
              .append(" inventoryLevel { id } userErrors { field message } }\n");
        }
        return sb.append("}\n").toString();
    }

    @Override
    public List<ActivationResult> activateInventoryItems(String shopDomain, String token, String locationGid,
                                                         List<ActivationRequest> requests) {
        List<List<ActivationRequest>> batches = chunks(requests, ACTIVATION_BATCH_SIZE);
        if (batches.size() <= 1) {
            return batches.isEmpty() ? List.of() : activateBatch(shopDomain, token, locationGid, batches.get(0));
        }
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(
            Math.min(ACTIVATION_CONCURRENCY, batches.size()));
        try {
            List<java.util.concurrent.Future<List<ActivationResult>>> futures = new ArrayList<>();
            for (List<ActivationRequest> batch : batches) {
                futures.add(pool.submit(() -> activateBatch(shopDomain, token, locationGid, batch)));
            }
            List<ActivationResult> out = new ArrayList<>(requests.size());
            for (int b = 0; b < futures.size(); b++) {
                try {
                    out.addAll(futures.get(b).get());
                } catch (java.util.concurrent.ExecutionException e) {
                    // activateBatch never throws; kept so an unexpected error still yields one
                    // result per request instead of losing the whole batch's accounting.
                    out.addAll(failAll(batches.get(b), messageOf(e.getCause())));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new ShopifyException("Interrupted during batch activation", e);
                }
            }
            return out;
        } finally {
            pool.shutdownNow();
        }
    }

    private List<ActivationResult> activateBatch(String shopDomain, String token, String locationGid,
                                                 List<ActivationRequest> batch) {
        ObjectNode vars = mapper.createObjectNode().put("locationId", locationGid);
        for (int i = 0; i < batch.size(); i++) {
            vars.put("i" + i, batch.get(i).inventoryItemGid());
            vars.put("k" + i, batch.get(i).idempotencyKey());
        }
        // Reserve the batch's own cost (~10 per mutation + its selection) so consecutive batches
        // are paced to fit. Two in flight can still collide; a batch that exhausts the THROTTLED
        // retries is sent again (inventoryActivate is idempotent — same keys, same parameters).
        int reserve = ACTIVATION_COST_PER_ALIAS * batch.size();
        JsonNode response = null;
        for (int attempt = 1; response == null; attempt++) {
            try {
                response = postGraphQL(shopDomain, token, batchActivateMutation(batch.size()), vars, reserve);
            } catch (ShopifyException e) {
                boolean throttled = e.getMessage() != null && e.getMessage().startsWith("Shopify API throttled");
                if (!throttled || attempt >= ACTIVATION_THROTTLE_ATTEMPTS) return failAll(batch, messageOf(e));
                log.warn("Batch activation throttled — resending batch of {} (attempt {}/{})",
                    batch.size(), attempt + 1, ACTIVATION_THROTTLE_ATTEMPTS);
            } catch (RuntimeException e) {
                return failAll(batch, messageOf(e));
            }
        }

        // Path-scoped errors belong to one alias; an error without a path belongs to the request.
        Map<String, String> aliasErrors = new java.util.HashMap<>();
        String requestError = null;
        for (JsonNode err : response.path("errors")) {
            JsonNode path = err.path("path");
            String msg = err.path("message").asText("unknown error");
            if (path.isArray() && !path.isEmpty()) aliasErrors.putIfAbsent(path.get(0).asText(), msg);
            else if (requestError == null) requestError = msg;
        }
        JsonNode data = response.path("data");

        List<ActivationResult> out = new ArrayList<>(batch.size());
        for (int i = 0; i < batch.size(); i++) {
            String item = batch.get(i).inventoryItemGid();
            String alias = "a" + i;
            JsonNode node = data.path(alias);
            String error;
            if (aliasErrors.containsKey(alias)) {
                error = "inventoryActivate failed: " + aliasErrors.get(alias);
            } else if (node.isMissingNode() || node.isNull()) {
                error = requestError != null ? "Shopify GraphQL error: " + requestError
                                             : "inventoryActivate returned no result";
            } else {
                JsonNode userErrors = node.path("userErrors");
                String msg = userErrors.isArray() && !userErrors.isEmpty()
                    ? userErrors.get(0).path("message").asText("unknown error") : null;
                // Same tolerance as the single form: "already active" is success.
                error = msg == null || msg.toLowerCase().contains("already") ? null
                      : "inventoryActivate failed: " + msg;
            }
            out.add(new ActivationResult(item, error));
        }
        return out;
    }

    private static List<ActivationResult> failAll(List<ActivationRequest> batch, String error) {
        List<ActivationResult> out = new ArrayList<>(batch.size());
        for (ActivationRequest r : batch) out.add(new ActivationResult(r.inventoryItemGid(), error));
        return out;
    }

    private static String messageOf(Throwable e) {
        return e == null ? "unknown error" : e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
    }

    @Override
    public String fetchGrantedScopes(String shopDomain, String token) {
        try {
            String url = "https://" + shopDomain + "/admin/oauth/access_scopes.json";
            JsonNode body = restClient.get()
                .uri(url)
                .header("X-Shopify-Access-Token", token)
                .retrieve()
                .body(JsonNode.class);
            if (body == null) return null;
            JsonNode scopes = body.path("access_scopes");
            if (!scopes.isArray()) return null;
            List<String> handles = new ArrayList<>();
            for (JsonNode scope : scopes) {
                String handle = scope.path("handle").asText(null);
                if (handle != null) handles.add(handle);
            }
            return String.join(",", handles);
        } catch (Exception e) {
            log.warn("Could not fetch granted scopes for {}: {} — caller must not overwrite a " +
                      "previously-known-good access_token_scopes value with this null result",
                      shopDomain, e.getMessage());
            return null;
        }
    }

    // ---- GraphQL execution + throttle handling --------------------------

    @Override
    public JsonNode executeGraphQLPublic(String shopDomain, String token, String query, JsonNode variables) {
        return executeGraphQL(shopDomain, token, query, variables);
    }

    @Override
    public JsonNode executeGraphQLResponsePublic(String shopDomain, String token, String query, JsonNode variables) {
        return postGraphQL(shopDomain, token, query, variables);
    }

    /**
     * Shopify-native returns S5a — ONE attempt, self-contained like {@link #pushTransferOut} (never postGraphQL: its
     * retry / throttle loop would re-send a returnCreate). Classification: see {@link ReturnsWriteResponse}. Never logs
     * or keeps a response body in {@code reason}.
     */
    @Override
    public ReturnsWriteResponse executeReturnsWriteOnce(String shopDomain, String token, String mutation,
                                                        JsonNode variables, String field) {
        String url = "https://" + shopDomain + "/admin/api/" + apiVersion + "/graphql.json";
        ObjectNode body = mapper.createObjectNode().put("query", mutation);
        body.set("variables", variables);
        JsonNode response;
        try {
            response = restClient.post()
                .uri(url)
                .header("X-Shopify-Access-Token", token)
                .header("Content-Type", "application/json")
                .body(body)
                .retrieve()
                .body(JsonNode.class);
        } catch (HttpClientErrorException e) {
            int code = e.getStatusCode().value();
            return ReturnsWriteResponse.of(code == 403 ? ReturnsWriteResponse.Kind.ACCESS_DENIED
                : ReturnsWriteResponse.Kind.DEFINITE, null, null, "HTTP " + code);
        } catch (HttpServerErrorException e) {
            return ReturnsWriteResponse.of(ReturnsWriteResponse.Kind.AMBIGUOUS, null, null,
                "HTTP " + e.getStatusCode().value());
        } catch (ResourceAccessException e) {
            return ReturnsWriteResponse.of(ReturnsWriteResponse.Kind.AMBIGUOUS, null, null,
                "no response (" + e.getClass().getSimpleName() + ")");
        } catch (RestClientException e) {
            return ReturnsWriteResponse.of(ReturnsWriteResponse.Kind.AMBIGUOUS, null, null,
                "unreadable response (" + e.getClass().getSimpleName() + ")");
        }
        if (response == null) {
            return ReturnsWriteResponse.of(ReturnsWriteResponse.Kind.AMBIGUOUS, null, null, "empty response");
        }
        JsonNode data = response.get("data");
        JsonNode errors = response.get("errors");
        if (errors != null && errors.isArray() && errors.size() > 0) {
            List<String> codes = graphQLErrorCodes(errors);
            boolean noData = data == null || data.isNull() || data.path(field).isNull() || data.path(field).isMissingNode();
            boolean onlyThrottled = codes.stream().allMatch("THROTTLED"::equals);
            if (onlyThrottled && (data == null || data.isNull())) {
                return ReturnsWriteResponse.of(ReturnsWriteResponse.Kind.DEFINITE, null, response, "THROTTLED");
            }
            if (codes.contains("ACCESS_DENIED") && noData) {
                return ReturnsWriteResponse.of(ReturnsWriteResponse.Kind.ACCESS_DENIED, null, response, "ACCESS_DENIED");
            }
            // R4 fix 1 (2026-12-11): the document / its variables failed GraphQL validation, so Shopify never ran it
            // ("If your query or its variables fail validation, then the mutation doesn't run." — Admin API docs).
            // Only when there is no data at all and EVERY error carries a validation code; an unknown code stays
            // AMBIGUOUS.
            if ((data == null || data.isNull()) && ReturnsWriteResponse.allValidationErrors(errors)) {
                return ReturnsWriteResponse.of(ReturnsWriteResponse.Kind.DEFINITE, null, response,
                    "GraphQL validation " + codes);
            }
            return ReturnsWriteResponse.of(ReturnsWriteResponse.Kind.AMBIGUOUS, null, response,
                "GraphQL error " + codes);
        }
        if (data == null || data.isNull()) {
            return ReturnsWriteResponse.of(ReturnsWriteResponse.Kind.AMBIGUOUS, null, response, "no data");
        }
        JsonNode payload = data.get(field);
        if (payload == null || payload.isNull()) {
            return ReturnsWriteResponse.of(ReturnsWriteResponse.Kind.AMBIGUOUS, null, response, "no payload");
        }
        JsonNode userErrors = payload.path("userErrors");
        if (userErrors.isArray() && !userErrors.isEmpty()) {
            List<String> codes = new ArrayList<>();
            for (JsonNode ue : userErrors) {
                String c = ue.path("code").asText("");
                codes.add(c.matches("[A-Za-z0-9_]{1,64}") ? c : "NO_CODE");
            }
            return new ReturnsWriteResponse(ReturnsWriteResponse.Kind.DEFINITE, payload, response,
                "userErrors " + codes, List.copyOf(codes));
        }
        return ReturnsWriteResponse.of(ReturnsWriteResponse.Kind.OK, payload, response, null);
    }

    private JsonNode executeGraphQL(String shopDomain, String token, String query, JsonNode variables) {
        JsonNode response = postGraphQL(shopDomain, token, query, variables);
        JsonNode errors = response.get("errors");
        if (errors != null && errors.isArray() && errors.size() > 0) {
            throw new ShopifyException("Shopify GraphQL error: " + errors.get(0).path("message").asText());
        }
        JsonNode data = response.get("data");
        if (data == null) throw new ShopifyException("Shopify GraphQL response has no data field");
        return data;
    }

    /**
     * The transport under executeGraphQL(): HTTP (Resilience4j retry on connection errors), 4xx/5xx
     * translation, THROTTLED sleep-and-retry, and the proactive slow-down when the cost bucket runs
     * low. Returns the WHOLE response (data + errors) so a caller that sends several aliased fields
     * can attribute a path-scoped error to its own alias instead of failing the others.
     */
    private JsonNode postGraphQL(String shopDomain, String token, String query, JsonNode variables) {
        return postGraphQL(shopDomain, token, query, variables, 200);
    }

    /**
     * @param reserveCost the proactive slow-down waits until at least this many cost points are
     *                    back in the bucket (never below 200). A caller that sends a run of
     *                    same-sized expensive requests (batch activation: ~11 points per alias)
     *                    passes that request's cost, so the next one fits instead of throttling.
     */
    private JsonNode postGraphQL(String shopDomain, String token, String query, JsonNode variables, int reserveCost) {
        String url = "https://" + shopDomain + "/admin/api/" + apiVersion + "/graphql.json";
        ObjectNode body = mapper.createObjectNode().put("query", query).set("variables", variables);

        for (int attempt = 0; attempt <= MAX_THROTTLE_RETRIES; attempt++) {
            // HttpClientErrorException (4xx) and HttpServerErrorException (5xx) are NOT in
            // Resilience4j retryExceptions, so they propagate from .get() on the first attempt.
            // Translate them to ShopifyException/ShopifyTransientException here so callers
            // always receive a typed Shopify exception instead of a raw Spring HTTP exception.
            // Without this translation, 4xx leaks through registerWebhook's catch(ShopifyException)
            // and reaches JobRunr as an unhandled exception, triggering the retry storm.
            JsonNode response;
            try {
                response = Retry.decorateSupplier(retry, () ->
                    restClient.post()
                        .uri(url)
                        .header("X-Shopify-Access-Token", token)
                        .header("Content-Type", "application/json")
                        .body(body)
                        .retrieve()
                        .body(JsonNode.class)
                ).get();
            } catch (HttpClientErrorException e) {
                throw new ShopifyException(
                        "Shopify GraphQL HTTP " + e.getStatusCode().value()
                        + " for " + shopDomain + ": " + e.getResponseBodyAsString(), e);
            } catch (HttpServerErrorException e) {
                throw new ShopifyTransientException(
                        "Shopify GraphQL HTTP " + e.getStatusCode().value()
                        + " for " + shopDomain, e);
            }

            if (response == null) throw new ShopifyException("Shopify GraphQL returned null response");

            // Check for THROTTLED error before inspecting data.
            JsonNode errors = response.get("errors");
            boolean hasErrors = errors != null && errors.isArray() && errors.size() > 0;
            if (hasErrors) {
                String code = errors.get(0).path("extensions").path("code").asText("");
                if ("THROTTLED".equals(code)) {
                    if (attempt == MAX_THROTTLE_RETRIES) {
                        throw new ShopifyException("Shopify API throttled after " + attempt + " retries");
                    }
                    long waitMs = computeThrottleWaitMs(response);
                    log.warn("Shopify THROTTLED — sleeping {}ms before retry {}/{}", waitMs, attempt + 1, MAX_THROTTLE_RETRIES);
                    sleep(waitMs);
                    continue;
                }
                // A plain error response (no data) goes straight back to the caller, unpaced —
                // exactly as before this method was split out of executeGraphQL().
                JsonNode data = response.get("data");
                if (data == null || data.isNull()) return response;
            }

            // Proactively slow down if the cost bucket is running low (< 200 units remaining).
            // Prevents hitting THROTTLED on the next request in a tight pagination loop.
            JsonNode throttle = response.path("extensions").path("cost").path("throttleStatus");
            if (!throttle.isMissingNode()) {
                double available = throttle.path("currentlyAvailable").asDouble(1000);
                double restoreRate = throttle.path("restoreRate").asDouble(50);
                double reserve = Math.max(200, reserveCost);
                if (available < reserve && restoreRate > 0) {
                    long waitMs = (long) ((reserve - available) / restoreRate * 1000) + THROTTLE_MIN_WAIT_MS;
                    log.debug("Shopify cost bucket low ({} available) — sleeping {}ms", (long) available, waitMs);
                    sleep(waitMs);
                }
            }
            return response;
        }
        throw new ShopifyException("Unreachable: throttle retry loop exhausted");
    }

    // ---- response parsing -----------------------------------------------

    private List<Variant> parseVariants(JsonNode conn) {
        List<Variant> variants = new ArrayList<>();
        for (JsonNode ve : conn.path("edges")) {
            JsonNode vn = ve.path("node");
            String priceStr = vn.path("price").asText(null);
            variants.add(new Variant(
                    vn.path("id").asText(),
                    nullableText(vn, "sku"),
                    vn.path("title").asText(""),
                    priceStr != null ? new BigDecimal(priceStr) : null,
                    nullableText(vn.path("inventoryItem"), "id")));
        }
        return variants;
    }

    private List<Order> parseOrders(JsonNode conn) {
        List<Order> out = new ArrayList<>();
        for (JsonNode edge : conn.path("edges")) {
            JsonNode node = edge.path("node");

            // Build B: customer PII stays in the node (raw) — ShopifySyncService.UPSERT_ORDER reads it with
            // the shared SQL precedence (V144). The record's three PII fields are left null.
            String phone = null;
            String customerName = null;
            JsonNode shippingAddr = null;

            String priceStr = node.path("currentTotalPriceSet").path("shopMoney").path("amount").asText(null);
            BigDecimal totalPrice = priceStr != null ? new BigDecimal(priceStr) : BigDecimal.ZERO;

            List<String> gateways = new ArrayList<>();
            for (JsonNode gw : node.path("paymentGatewayNames")) gateways.add(gw.asText());

            List<LineItem> lines = new ArrayList<>();
            for (JsonNode le : node.path("lineItems").path("edges")) {
                JsonNode ln = le.path("node");
                String variantGid = ln.path("variant").path("id").asText(null);
                Integer current = ln.path("currentQuantity").isIntegralNumber() ? ln.path("currentQuantity").asInt() : null;
                lines.add(new LineItem(ln.path("id").asText(), ln.path("quantity").asInt(1), variantGid, current,
                                       paidUnitPrice(ln)));
            }

            Instant createdAt = Instant.parse(node.path("createdAt").asText());

            out.add(new Order(
                    node.path("id").asText(),
                    node.path("name").asText(),
                    customerName,
                    phone,
                    shippingAddr,
                    node.path("displayFinancialStatus").asText(null),
                    gateways,
                    totalPrice,
                    lines,
                    createdAt,
                    node));
        }
        return out;
    }

    // ---- helpers --------------------------------------------------------

    /** Shopify's unit price after all discounts, as its decimal text; null when absent or not a plain decimal. */
    static String paidUnitPrice(JsonNode line) {
        JsonNode amount = line.path("discountedUnitPriceAfterAllDiscountsSet").path("shopMoney").path("amount");
        if (!amount.isTextual() && !amount.isNumber()) return null;
        String text = amount.asText().trim();
        return PLAIN_DECIMAL.matcher(text).matches() ? text : null;
    }

    private static final java.util.regex.Pattern PLAIN_DECIMAL = java.util.regex.Pattern.compile("^-?[0-9]+(\\.[0-9]+)?$");

    /** A top-level error whose extensions.code is MAX_COST_EXCEEDED (Shopify refused the query before running it). */
    static boolean hasMaxCostExceeded(JsonNode response) {
        JsonNode errors = response.get("errors");
        if (errors == null || !errors.isArray()) return false;
        for (JsonNode e : errors) {
            if ("MAX_COST_EXCEEDED".equals(e.path("extensions").path("code").asText(null))) return true;
        }
        return false;
    }

    /** Per shop: until when the priced order queries are skipped after Shopify refused one as too expensive. */
    private final java.util.concurrent.ConcurrentHashMap<String, Instant> linePricesOffUntil =
            new java.util.concurrent.ConcurrentHashMap<>();

    static final Duration LINE_PRICES_OFF_TTL = Duration.ofHours(1);

    private boolean linePricesAllowed(String shopDomain) {
        Instant until = linePricesOffUntil.get(shopDomain);
        return until == null || Instant.now().isAfter(until);
    }

    /** Remember the refusal for this shop and return false (the caller retries the same page without prices). */
    private boolean noLinePrices(String shopDomain, String what) {
        log.warn("Shopify {}: MAX_COST_EXCEEDED with line prices on {} — retrying without them (for {})",
                 what, shopDomain, LINE_PRICES_OFF_TTL);
        linePricesOffUntil.put(shopDomain, Instant.now().plus(LINE_PRICES_OFF_TTL));
        return false;
    }

    private long computeThrottleWaitMs(JsonNode response) {
        JsonNode cost = response.path("extensions").path("cost");
        double requested  = cost.path("requestedQueryCost").asDouble(50);
        double available  = cost.path("throttleStatus").path("currentlyAvailable").asDouble(0);
        double restoreRate = cost.path("throttleStatus").path("restoreRate").asDouble(50);
        if (restoreRate <= 0) return 2000;
        return Math.max((long) ((requested - available) / restoreRate * 1000) + THROTTLE_MIN_WAIT_MS, 1000);
    }

    private static String nullableText(JsonNode node, String field) {
        JsonNode n = node.get(field);
        return (n == null || n.isNull()) ? null : n.asText(null);
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new ShopifyException("Interrupted during throttle wait", e); }
    }
}
