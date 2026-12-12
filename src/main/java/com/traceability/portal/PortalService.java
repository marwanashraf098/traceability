package com.traceability.portal;

import com.traceability.courier.GenericPortalReturns;
import com.traceability.inventory.ShipmentLinkService;
import com.traceability.tenancy.TenantContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.util.*;

/**
 * Public returns portal (Step 4a): config + order lookup. Unauthenticated.
 *
 * Tenancy: every call first resolves the slug via hatch #14
 * ({@code resolve_tenant_by_portal_slug} — tenant id only, nothing else crosses the
 * boundary), then does ALL tenant work inside {@code TenantContext.runAs(tenantId, tx…)}
 * on the app_user datasource, so RLS scopes every query — the same shape as the Bosta
 * webhook (hatch #4 → runAs). Queries also filter tenant_id explicitly (defence in depth).
 *
 * Lookup never reveals which check failed: every failure is the same {@link Outcome#NOT_FOUND}.
 * The response carries no customer name, phone, email or address.
 *
 * Programmatic transactions (not @Transactional) so tests can construct this service on a
 * real app_user connection — see PortalLookupRlsTest.
 */
@Service
public class PortalService {

    public static final List<String> REASON_CODES =
        List.of("wrong_size", "damaged", "not_as_pictured", "wrong_item", "changed_mind", "other");

    static final int THROTTLE_MAX_FAILURES = 5;
    static final int THROTTLE_WINDOW_MINUTES = 60;
    /** P1 (V159): failed lookups per client IP (HMAC'd) per tenant in the same window, across order keys. */
    static final int IP_THROTTLE_MAX_FAILURES = 20;

    /**
     * P4c adds three answers of the on-demand lookup (only when portal.preconnect.lookup-enabled):
     * TOO_OLD (body {date}: orders placed before it can't be looked up online), UNAVAILABLE (this store
     * can't look up old orders online now), BUSY (try again in a minute). Every other miss stays NOT_FOUND.
     */
    public enum Outcome { SUCCESS, NOT_FOUND, THROTTLED, TOO_OLD, UNAVAILABLE, BUSY }

    public record LookupResult(Outcome outcome, Map<String, Object> body) {
        static LookupResult notFound()  { return new LookupResult(Outcome.NOT_FOUND, null); }
        static LookupResult throttled() { return new LookupResult(Outcome.THROTTLED, null); }
    }

    /** P4c — the on-demand lookup (absent on hand-built instances: today's behaviour). */
    private PortalOnDemandLookup onDemand;
    private long onDemandMinMillis = 4000;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setOnDemand(PortalOnDemandLookup onDemand,
                            @org.springframework.beans.factory.annotation.Value("${portal.preconnect.min-duration-ms:4000}")
                            long minMillis) {
        this.onDemand = onDemand;
        this.onDemandMinMillis = minMillis;
    }

    /**
     * Returns portal fees F2 — on for a tenant only when {@link PortalFeesRollout} says so (the global flag, or the
     * tenant in TRACED_PORTAL_FEES_TENANTS) AND the paid-price resolver is wired (absent on hand-built instances:
     * today's behaviour). Off = every lookup / submit exactly as before.
     */
    private PortalFeesRollout fees = PortalFeesRollout.of(false);
    private OrderLinePaidPrices paidPrices;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setFees(OrderLinePaidPrices paidPrices, PortalFeesRollout rollout) {
        this.paidPrices = paidPrices;
        this.fees = rollout == null ? PortalFeesRollout.of(false) : rollout;
    }

    /** Hand-built instances (tests): fees on or off for every tenant. */
    public void setFees(OrderLinePaidPrices paidPrices, boolean enabled) {
        setFees(paidPrices, PortalFeesRollout.of(enabled));
    }

    /** Fees on for this tenant (rollout AND a paid-price resolver). */
    private boolean feesOn(UUID tenantId) {
        return paidPrices != null && fees.on(tenantId);
    }

    /** Fees on for some tenant — false = no per-tenant question, today's path for everyone. */
    private boolean feesAnywhere() {
        return paidPrices != null && fees.anyOn();
    }

    private final JdbcTemplate        jdbc;
    private final TransactionTemplate tx;
    private final PortalTokenService  tokens;
    private final PickupAreaService   pickupAreas;
    private final PickupBookingScheduler bookingScheduler;

    /** S5a — an auto-approved request's Shopify return (listed tenants only). */
    private ShopifyReturnSyncScheduler shopifyReturnSync;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setShopifyReturnSync(ShopifyReturnSyncScheduler shopifyReturnSync) {
        this.shopifyReturnSync = shopifyReturnSync;
    }

    /** Without a scheduler (tests on an app_user connection): auto-approval never enqueues a booking. */
    public PortalService(JdbcTemplate jdbc, PlatformTransactionManager txm, PortalTokenService tokens) {
        this(jdbc, txm, tokens, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public PortalService(JdbcTemplate jdbc, PlatformTransactionManager txm, PortalTokenService tokens,
                         PickupBookingScheduler bookingScheduler) {
        this.bookingScheduler = bookingScheduler;
        this.jdbc        = jdbc;
        this.tx          = new TransactionTemplate(txm);
        this.tokens      = tokens;
        // Built on the same JdbcTemplate (not injected) so a test that constructs this service
        // on an app_user connection gets pickup-area reads on that connection too.
        this.pickupAreas = new PickupAreaService(jdbc);
        this.requests    = new ReturnRequestLifecycle(jdbc);
    }

    /** Step 4d-1: request history, on this service's own JdbcTemplate. */
    private final ReturnRequestLifecycle requests;

    /** V281 — "Allow returns (refunds)": off = no new refund request (caller's transaction and tenant). */
    private boolean refundsEnabled(UUID tenantId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT portal_refunds_enabled FROM tenants WHERE id = ?", Boolean.class, tenantId));
    }

    private boolean exchangesEnabled(UUID tenantId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT portal_exchanges_enabled FROM tenants WHERE id = ?", Boolean.class, tenantId));
    }

    /**
     * G4b fix — whether THIS order may be exchanged. An order shipped with another courier: "Allow exchanges"
     * (the order is portal-eligible only through GenericPortalReturns.routeGeneric). A Bosta order: "Allow
     * exchanges", and — on a store that accepts returns for other couriers, where "Allow exchanges" no longer
     * implies Bosta pickup booking — Bosta pickup booking on. A store without the other-couriers switch: exactly
     * "Allow exchanges", as before.
     */
    private boolean exchangesForOrder(UUID tenantId, UUID orderId) {
        if (GenericPortalReturns.routeGeneric(jdbc, tenantId, orderId)) return exchangesEnabled(tenantId);
        return Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT portal_exchanges_enabled AND (NOT portal_generic_returns_enabled OR portal_pickup_booking) " +
            "FROM tenants WHERE id = ?", Boolean.class, tenantId));
    }

    /** Hatch #14. Null for an unknown or disabled slug. */
    public UUID resolveTenant(String slug) {
        if (slug == null || slug.isBlank()) return null;
        return jdbc.queryForObject("SELECT resolve_tenant_by_portal_slug(?)", UUID.class, slug);
    }

    /** Empty for an unknown/disabled slug. */
    public Optional<Map<String, Object>> config(String slug) {
        UUID tenantId = resolveTenant(slug);
        if (tenantId == null) return Optional.empty();
        return Optional.ofNullable(TenantContext.runAs(tenantId, () -> tx.execute(s -> {
            Map<String, Object> t = jdbc.queryForMap(
                "SELECT name, customer_return_window_days, portal_auto_approve, " +
                "       portal_logo_url, portal_brand_color, portal_policy_text, portal_pickup_booking, " +
                "       portal_exchanges_enabled, portal_font, portal_refund_methods, portal_require_photos, " +
                "       portal_title_en, portal_title_ar, portal_refunds_enabled, " +
                "       (SELECT a.sha256 FROM portal_assets a " +
                "        WHERE a.id = tenants.portal_logo_asset_id AND a.tenant_id = tenants.id) AS logo_sha256 " +
                "FROM tenants WHERE id = ?", tenantId);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("storeName", t.get("name"));
            body.put("returnWindowDays", t.get("customer_return_window_days"));
            body.put("reasonCodes", REASON_CODES);
            // P1 precedence: uploaded logo (served by this app — CSP 'self'; ?v= changes with the
            // logo so a replacement shows at once) > Shopify Files link > null (store-name wordmark).
            String logoSha = (String) t.get("logo_sha256");
            body.put("logoUrl", logoSha != null ? PortalLogoService.publicUrl(slug, logoSha) : t.get("portal_logo_url"));
            body.put("brandColor", t.get("portal_brand_color"));
            body.put("policyText", t.get("portal_policy_text"));
            body.put("autoApprove", t.get("portal_auto_approve"));
            body.put("pickupBooking", t.get("portal_pickup_booking"));
            // Step 5b: present only when the store offers exchanges (absent, not false, otherwise —
            // stores without exchanges get exactly the pre-5b config).
            if (Boolean.TRUE.equals(t.get("portal_exchanges_enabled"))) {
                body.put("exchangesEnabled", true);
                // V248: the reasons that allow "Replace with the same item" (ReplacementRule — present only with exchanges).
                body.put("replacementReasons", ReplacementRule.DEFECT_REASONS);
            }
            body.put("font", t.get("portal_font"));
            // P2: present only when the store asks how to refund (absent, not [], otherwise —
            // stores without refund methods get exactly the P1 config).
            List<String> stored = PortalSettingsService.textArray(t.get("portal_refund_methods"));
            List<String> refundMethods = RefundDetails.METHODS.stream().filter(stored::contains).toList();
            if (!refundMethods.isEmpty()) body.put("refundMethods", refundMethods);
            // P3: whether each line needs 1–3 photos (always present).
            body.put("requirePhotos", Boolean.TRUE.equals(t.get("portal_require_photos")));
            // Non-Bosta couriers G4a: present only when the store accepts returns for orders shipped with
            // other couriers AND has shipped with one (absent otherwise — a Bosta-only store's config is unchanged).
            if (GenericPortalReturns.offersOtherCouriers(jdbc, tenantId)) body.put("otherCouriers", true);
            // V281: the step-1 heading per language — each key present only when the store set it (absent = the
            // portal's default for that language), so every other config is unchanged.
            if (t.get("portal_title_en") != null) body.put("titleEn", t.get("portal_title_en"));
            if (t.get("portal_title_ar") != null) body.put("titleAr", t.get("portal_title_ar"));
            // V281: present (false) only when the store doesn't take returns — the portal is then exchange-only.
            if (Boolean.FALSE.equals(t.get("portal_refunds_enabled"))) body.put("refundsEnabled", false);
            return body;
        })));
    }

    /** Empty for an unknown/disabled slug; otherwise SUCCESS / NOT_FOUND / THROTTLED. No per-IP throttle. */
    public Optional<LookupResult> lookup(String slug, String orderNumber, String phone) {
        return lookup(slug, orderNumber, phone, null);
    }

    /**
     * P1: {@code clientIp} feeds the per-IP failure throttle (stored only as an HMAC). An IP over
     * {@link #IP_THROTTLE_MAX_FAILURES} failed lookups in the window gets the generic NOT_FOUND —
     * the same answer as a wrong order or phone — and the attempt is not recorded.
     */
    public Optional<LookupResult> lookup(String slug, String orderNumber, String phone, String clientIp) {
        UUID tenantId = resolveTenant(slug);
        if (tenantId == null) return Optional.empty();
        String ipHash = tokens.clientIpHash(clientIp);
        boolean onDemandOn = onDemand != null && onDemand.enabled();
        long started = System.nanoTime();
        Attempt first = TenantContext.runAs(tenantId,
            () -> tx.execute(s -> lookupInTenant(tenantId, orderNumber, phone, ipHash, onDemandOn, null)));
        if (!first.dbMiss() || !onDemandOn) return Optional.of(first.result());

        // P4c: the DB found nothing — look the order up in Shopify + Bosta (no transaction open). Every
        // outcome but BUSY takes at least onDemandMinMillis, so the response time never says whether the
        // number and the phone matched.
        PortalOnDemandLookup.Result r = onDemand.fetch(tenantId, first.raw(), first.stripped(), first.orderKey(), phone, ipHash,
            started + onDemandMinMillis * 1_000_000L);
        LookupResult out = switch (r.kind()) {
            case FETCHED -> TenantContext.runAs(tenantId,
                () -> tx.execute(s -> lookupInTenant(tenantId, orderNumber, phone, ipHash, false, "fetched"))).result();
            case SKIP -> record(tenantId, first, null, LookupResult.notFound());
            // A store that can never look old orders up: today's answer, unpadded (see below).
            case INELIGIBLE -> record(tenantId, first, null, LookupResult.notFound());
            case NOT_FOUND -> record(tenantId, first, "not_found", LookupResult.notFound());
            case TOO_OLD -> record(tenantId, first, "too_old",
                new LookupResult(Outcome.TOO_OLD, Map.of("date", r.tooOldBefore().toString())));
            case UNAVAILABLE -> record(tenantId, first, "unavailable", new LookupResult(Outcome.UNAVAILABLE, null));
            case BUSY -> record(tenantId, first, "busy", new LookupResult(Outcome.BUSY, null));
        };
        if (out.outcome() != Outcome.BUSY && r.kind() != PortalOnDemandLookup.Kind.INELIGIBLE) padTo(started, onDemandMinMillis);
        return Optional.of(out);
    }

    private LookupResult record(UUID tenantId, Attempt a, String ondemandOutcome, LookupResult result) {
        TenantContext.runAs(tenantId, () -> tx.execute(s -> {
            recordAttempt(tenantId, a.orderKey(), false, a.ipHash(), ondemandOutcome);
            return null;
        }));
        return result;
    }

    private static void padTo(long startedNanos, long minMillis) {
        long remaining = minMillis - (System.nanoTime() - startedNanos) / 1_000_000L;
        if (remaining <= 0) return;
        try {
            Thread.sleep(remaining);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** One pass of the DB lookup. {@code dbMiss}: the order wasn't found (not throttled) — on-demand may run. */
    private record Attempt(LookupResult result, boolean dbMiss, String raw, String stripped, String orderKey, String ipHash) {}

    /**
     * {@code deferMiss}: on a DB miss, don't record the failed attempt — the on-demand path records it
     * with its outcome. {@code ondemandOutcome}: stored on this attempt's row (P4c, V165).
     */
    private Attempt lookupInTenant(UUID tenantId, String orderNumberRaw, String phoneRaw, String ipHash,
                                   boolean deferMiss, String ondemandOutcome) {
        String raw      = orderNumberRaw == null ? "" : orderNumberRaw.replaceAll("\\s+", "");
        String stripped = raw.startsWith("#") ? raw.substring(1) : raw;
        String orderKey = stripped.toLowerCase(Locale.ROOT);

        // 1. Throttle first — counts failures only, per tenant + order key, last 60 min.
        //    A throttled call is NOT recorded: only real attempts count, so the lockout lifts
        //    60 minutes after the 5th real failure no matter how often the caller retries.
        Integer recentFailures = jdbc.queryForObject(
            "SELECT COUNT(*) FROM portal_lookup_attempts " +
            "WHERE tenant_id = ? AND order_key = ? AND success = false " + NOT_THE_CUSTOMERS_FAULT +
            "  AND attempted_at > now() - (interval '1 minute' * ?)",
            Integer.class, tenantId, orderKey, THROTTLE_WINDOW_MINUTES);
        if (recentFailures != null && recentFailures >= THROTTLE_MAX_FAILURES) {
            return new Attempt(LookupResult.throttled(), false, raw, stripped, orderKey, ipHash);
        }
        // P1: per client IP, across order keys — answered like any other miss, not recorded.
        if (ipHash != null) {
            Integer ipFailures = jdbc.queryForObject(
                "SELECT COUNT(*) FROM portal_lookup_attempts " +
                "WHERE tenant_id = ? AND ip_hash = ? AND success = false " + NOT_THE_CUSTOMERS_FAULT +
                "  AND attempted_at > now() - (interval '1 minute' * ?)",
                Integer.class, tenantId, ipHash, THROTTLE_WINDOW_MINUTES);
            if (ipFailures != null && ipFailures >= IP_THROTTLE_MAX_FAILURES) {
                return new Attempt(LookupResult.notFound(), false, raw, stripped, orderKey, ipHash);
            }
        }

        Map<String, Object> order = findEligibleOrder(tenantId, raw, stripped, phoneRaw);
        if (order == null) {
            if (!deferMiss) recordAttempt(tenantId, orderKey, false, ipHash, ondemandOutcome);
            return new Attempt(LookupResult.notFound(), true, raw, stripped, orderKey, ipHash);
        }

        UUID orderId = (UUID) order.get("id");
        List<Map<String, Object>> lines = returnableLines(tenantId, orderId);
        // Step 6a: the order's UNTRACKED lines (no allocation of any status) — keyed by order line.
        lines.addAll(untrackedLines(tenantId, orderId));
        recordAttempt(tenantId, orderKey, true, ipHash, ondemandOutcome);
        // Step 5b: when the store offers exchanges, each line also carries what it could be
        // exchanged for (siblings of the same product, in stock or not) — absent otherwise.
        // G4b fix: per order (a Bosta order on a store whose exchanges are on for other couriers only gets none).
        boolean orderExchanges = exchangesForOrder(tenantId, orderId);
        if (orderExchanges) {
            Map<UUID, com.traceability.inventory.VariantStockService.VariantStock> stock =
                new com.traceability.inventory.VariantStockService(jdbc).computeAll();
            ExchangeOptions options = new ExchangeOptions(jdbc);
            for (Map<String, Object> line : lines) {
                line.putAll(options.forVariant(tenantId, UUID.fromString((String) line.get("variantId")), stock));
            }
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("token",       tokens.issue(tenantId, orderId));
        body.put("orderNumber", order.get("number"));
        body.put("deliveredAt", ((Timestamp) order.get("delivered_at")).toInstant().toString());
        body.put("lines",       lines);
        // Step 4c-2: the pickup area choice — only when this tenant books Bosta pickups and
        // the delivery city has pickup-available districts. City and district names only.
        // Non-Bosta couriers G4a: an order shipped with another courier — the merchant books its pickup with
        // that courier, so no Bosta pickup area is offered; the per-order key below exists only for it.
        boolean generic = GenericPortalReturns.routeGeneric(jdbc, tenantId, orderId);
        Optional<PickupAreaService.CityAreas> offer = generic ? Optional.empty() : pickupOffer(tenantId, orderId);
        Map<String, Object> pickup = offer.map(a -> a.toJson(true)).orElse(null);
        // 2026-11-08: the original delivery had no district (Bosta still needs one for the pickup) — the area is
        // asked, pre-selected when the original address names exactly one of the city's districts (key present only
        // then; the customer confirms or changes it). Only the outcome is logged, never the address.
        if (pickup != null && offer.get().forwardDistrictId() == null) {
            DistrictGuesser.Guess g = pickupAreas.guessArea(tenantId, orderId, offer.get());
            if (g.districtId() != null) pickup.put("suggestedDistrictId", g.districtId());
            // ZONE_ONLY: the address names a zone with too many districts to pick one — the picker opens filtered to
            // that zone's districts (the customer can clear the filter). Present only then.
            if (g.outcome() == DistrictGuesser.Outcome.ZONE_ONLY) pickup.put("suggestedZoneDistrictIds", g.zoneDistrictIds());
            org.slf4j.LoggerFactory.getLogger(PortalService.class).info("Portal area guess tenant={} outcome={}", tenantId, g.outcome());
        }
        // Step 5c: in exchange mode only districts Bosta can deliver to AND collect from — the
        // key exists only when the tenant allows exchanges (exact-key tests rely on that).
        if (pickup != null && exchangesEnabled(tenantId)) {
            pickup.put("exchangeDistrictIds", pickupAreas.exchangeDistrictIds(offer.get().cityId()));
        }
        // V117: the cities a customer can choose for a different pickup address — every Bosta city
        // with a pickup-available district (names and ids only; the districts come per city from
        // GET /portal/{slug}/districts). Never a street address.
        if (pickup != null) {
            pickup.put("cities", pickupAreas.pickupCities().stream().map(PickupAreaService.City::toJson).toList());
        }
        body.put("pickup", pickup);
        // G4b fix: present (false) only when the store offers exchanges but not for this order — the portal then
        // skips the Return / Exchange choice. Absent otherwise, so every other lookup is unchanged.
        if (!orderExchanges && exchangesEnabled(tenantId)) body.put("exchangesOffered", false);
        if (generic) {
            Map<String, Object> other = new LinkedHashMap<>();
            other.put("carrierName", GenericPortalReturns.forwardCarrier(jdbc, tenantId, orderId));
            body.put("otherCourier", other);
        }
        // Merge exchange requests S2 (2026-12-01) — keys present only when they apply (every other lookup unchanged):
        // how many items one exchange may hold (a Bosta-exchanged order only); the order's open exchange the customer can
        // add to (requested, not booked); requests combined into another one ("combined with RR-…").
        if (orderExchanges && !generic) body.put("exchangeMaxItems", com.traceability.integrations.bosta.BostaV2Client.EXCHANGE_MAX_ITEMS);
        Map<String, Object> open = orderExchanges && !generic ? openExchange(tenantId, orderId) : null;
        if (open != null) body.put("openExchange", open);
        List<Map<String, Object>> combined = jdbc.queryForList(
            "SELECT rr.reference, m.reference AS \"combinedWith\" FROM return_requests rr " +
            "JOIN return_requests m ON m.id = rr.merged_into_request_id AND m.tenant_id = rr.tenant_id " +
            "WHERE rr.tenant_id = ? AND rr.order_id = ? ORDER BY rr.created_at, rr.id", tenantId, orderId);
        if (!combined.isEmpty()) body.put("combinedRequests", combined);
        // Returns portal fees F2: which fees apply to this order — present only when fees are on and at least one
        // applies (absent otherwise: every other lookup is unchanged). The amount depends on the items, reasons and
        // pickup area the customer chooses next, so the portal asks POST /quote for it (the same calculator as submit).
        if (feesOn(tenantId)) {
            // V281: no return fee is offered while returns are off (the rule stays stored).
            boolean refundFee = refundsEnabled(tenantId) && PortalAmounts.ruleEnabled(jdbc, tenantId, "refund");
            boolean exchangeFee = orderExchanges && PortalAmounts.ruleEnabled(jdbc, tenantId, "exchange");
            if (refundFee || exchangeFee) {
                Map<String, Object> fees = new LinkedHashMap<>();
                fees.put("refund", refundFee);
                fees.put("exchange", exchangeFee);
                body.put("fees", fees);
            }
            // F3: present only when this order can be exchanged AND a price difference can apply (a different product
            // allowed, or free variant swaps off). Then each same-product option also carries its current price — the
            // difference itself comes from POST /quote (it needs the price paid).
            PortalAmounts.ExchangePricing pricing = orderExchanges ? PortalAmounts.exchangePricing(jdbc, tenantId) : null;
            if (pricing != null && pricing.active()) {
                Map<String, Object> ep = new LinkedHashMap<>();
                ep.put("anyProduct", pricing.anyProduct());
                ep.put("freeVariantSwaps", pricing.freeSwaps());
                // V281: present (true) only when cheaper exchanges are blocked.
                if (pricing.blockCheaper()) ep.put("blockCheaper", true);
                body.put("exchangePricing", ep);
                addOptionPrices(tenantId, lines);
            }
        }
        return new Attempt(new LookupResult(Outcome.SUCCESS, body), false, raw, stripped, orderKey, ipHash);
    }

    /**
     * The pickup-area choice for this order, or empty: booking off, delivery city unknown, or
     * no pickup-available district in it. Lookup and submission both use this, so submission
     * requires a district exactly when lookup offered the choice.
     */
    private Optional<PickupAreaService.CityAreas> pickupOffer(UUID tenantId, UUID orderId) {
        boolean booking = Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT portal_pickup_booking FROM tenants WHERE id = ?", Boolean.class, tenantId));
        return booking ? pickupAreas.forOrder(tenantId, orderId) : Optional.empty();
    }

    // ── V117: districts for a different pickup address ─────────────────────────────

    public enum DistrictsOutcome { OK, UNAUTHORIZED }

    public record DistrictsResult(DistrictsOutcome outcome, Map<String, Object> body) {}

    /**
     * GET /api/v1/portal/{slug}/districts?cityId=…[&mode=exchange] — a city's pickup-available
     * districts (and, for an exchange, only those Bosta can also deliver to), grouped by zone in
     * order. Auth = the lookup token for this slug's tenant. Reference data only (bosta_districts);
     * an unknown city, or a store that doesn't book pickups, gets an empty list. Empty Optional for
     * an unknown/disabled slug.
     */
    public Optional<DistrictsResult> districts(String slug, String bearerToken, String cityId, boolean exchange) {
        UUID tenantId = resolveTenant(slug);
        if (tenantId == null) return Optional.empty();
        if (tokens.verify(bearerToken, tenantId).isEmpty()) {
            return Optional.of(new DistrictsResult(DistrictsOutcome.UNAUTHORIZED, null));
        }
        return Optional.of(new DistrictsResult(DistrictsOutcome.OK, TenantContext.runAs(tenantId, () -> tx.execute(s -> {
            boolean booking = Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT portal_pickup_booking FROM tenants WHERE id = ?", Boolean.class, tenantId));
            Optional<PickupAreaService.CityAreas> areas = booking
                ? pickupAreas.forCity(cityId, null, exchange) : Optional.empty();
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("cityId", cityId);
            body.put("districts", areas.map(a -> a.districts().stream().map(PickupAreaService.District::toJson).toList())
                .orElse(List.of()));
            return body;
        }))));
    }

    /**
     * The one order that matches number (raw / #-stripped / #-prefixed — same forms as the
     * Bosta businessReference matcher) AND phone (both sides canonicalised to 01XXXXXXXXX),
     * is not PII-redacted, and has a forward leg delivered within the return window.
     * Null on ANY failure, including ambiguity.
     */
    private Map<String, Object> findEligibleOrder(UUID tenantId, String raw, String stripped, String phoneRaw) {
        if (stripped.isEmpty()) return null;
        String phone = ShipmentLinkService.normalizePhone(phoneRaw);
        if (phone == null) return null;

        List<Map<String, Object>> matches = jdbc.queryForList(
            "SELECT o.id, o.number, o.pii_redacted_at FROM orders o " +
            "WHERE o.tenant_id = ? " +
            // S3a: a Shopify-native exchange shadow order (#…-X1) is never a customer's order to return —
            // never matched, even if its number or phone ever collided with the original's.
            "  AND o.external_id NOT LIKE 'internal:shopify-exchange:%' " +
            "  AND (o.number = ? OR o.number = ? OR o.number = ?) " +
            "  AND '0' || RIGHT(REGEXP_REPLACE(o.customer_phone, '[^0-9]', '', 'g'), 10) = ?",
            tenantId, raw, stripped, "#" + stripped, phone);
        if (matches.size() != 1) return null;
        Map<String, Object> order = matches.get(0);
        if (order.get("pii_redacted_at") != null) return null;

        Timestamp deliveredAt = deliveredWithinWindow(tenantId, (UUID) order.get("id"));
        if (deliveredAt == null) return null;

        Map<String, Object> result = new LinkedHashMap<>(order);
        result.put("delivered_at", deliveredAt);
        return result;
    }

    /**
     * The order's newest forward leg's delivered_at when it is within the tenant's return
     * window; null otherwise. Shared by lookup and submission (which re-checks from scratch).
     */
    private Timestamp deliveredWithinWindow(UUID tenantId, UUID orderId) {
        // P4b: a portal pre-connect order (V163) has no forward shipment in Traced — its window is
        // measured on the original Bosta delivery's time, stored when it was fetched. Never a forward leg.
        List<Map<String, Object>> portal = jdbc.queryForList(
            "SELECT o.portal_delivered_at AS delivered_at, " +
            "       (now() - o.portal_delivered_at <= interval '1 day' * t.customer_return_window_days) AS in_window " +
            "FROM orders o JOIN tenants t ON t.id = o.tenant_id " +
            "WHERE o.tenant_id = ? AND o.id = ? AND o.origin = 'portal_pre_connect'",
            tenantId, orderId);
        if (!portal.isEmpty()) {
            Map<String, Object> p = portal.get(0);
            if (p.get("delivered_at") == null || !Boolean.TRUE.equals(p.get("in_window"))) return null;
            return (Timestamp) p.get("delivered_at");
        }
        // Non-Bosta couriers G3: an order whose newest forward leg is another courier's never takes the Bosta
        // rule below. G4a: it is eligible only while the store accepts returns for other couriers and that leg
        // is DELIVERED (Shopify / Mark delivered) inside the window — GenericPortalReturns; null otherwise (G3).
        if (Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT " + com.traceability.courier.GenericShipments.newestForwardIsGenericSql("?"), Boolean.class, orderId))) {
            return GenericPortalReturns.deliveredWithinWindow(jdbc, tenantId, orderId);
        }
        List<Map<String, Object>> delivered = jdbc.queryForList(
            "SELECT s.delivered_at, " +
            "       (now() - s.delivered_at <= interval '1 day' * t.customer_return_window_days) AS in_window " +
            "FROM shipments s JOIN tenants t ON t.id = s.tenant_id " +
            "WHERE s.tenant_id = ? AND s.order_id = ? AND s.shipment_leg = 'forward' " +
            "  AND s.delivered_at IS NOT NULL " +
            "ORDER BY s.created_at DESC, s.id DESC LIMIT 1",
            tenantId, orderId);
        if (delivered.isEmpty() || !Boolean.TRUE.equals(delivered.get(0).get("in_window"))) return null;
        return (Timestamp) delivered.get(0).get("delivered_at");
    }

    /**
     * Delivered pieces of this order grouped by variant. returnableQuantity = delivered pieces
     * not already in an active return_request_items row; 0 when the variant is non_returnable.
     */
    private List<Map<String, Object>> returnableLines(UUID tenantId, UUID orderId) {
        return jdbc.query(
            "SELECT v.id AS variant_id, pr.title AS product_title, v.title AS variant_title, " +
            "       pr.image_url, v.non_returnable, " +
            "       COUNT(p.id) AS delivered_qty, " +
            "       COUNT(p.id) FILTER (WHERE NOT EXISTS ( " +
            "           SELECT 1 FROM return_request_items rri " +
            "           WHERE rri.piece_id = p.id AND rri.tenant_id = p.tenant_id AND rri.active)) AS free_qty " +
            "FROM pieces p " +
            "JOIN variants v  ON v.id  = p.variant_id " +
            "JOIN products pr ON pr.id = v.product_id " +
            "WHERE p.tenant_id = ? AND p.current_order_id = ? AND p.status = 'delivered'::piece_status " +
            "GROUP BY v.id, pr.title, v.title, pr.image_url, v.non_returnable " +
            "ORDER BY pr.title, v.title, v.id",
            (rs, i) -> {
                boolean nonReturnable = rs.getBoolean("non_returnable");
                Map<String, Object> line = new LinkedHashMap<>();
                line.put("variantId",          rs.getObject("variant_id", UUID.class).toString());
                line.put("productTitle",       rs.getString("product_title"));
                line.put("variantTitle",       rs.getString("variant_title"));
                line.put("imageUrl",           rs.getString("image_url"));
                line.put("deliveredQuantity",  rs.getInt("delivered_qty"));
                line.put("returnableQuantity", nonReturnable ? 0 : rs.getInt("free_qty"));
                line.put("nonReturnable",      nonReturnable);
                return line;
            },
            tenantId, orderId);
    }

    /**
     * Step 6a — THE per-line form of ShipmentLinkService.orderUntrackedSql (alias {@code oi}):
     * the order line has no tracking allocation (ShipmentLinkService.trackingAllocationSql). D4 (approved
     * 2026-11-16, BRK-47431-EG): a released allocation counts only when its piece really left with the order
     * (with_courier / delivered on its forward leg) — a line picked then unpicked is untracked again. A partially
     * allocated line is still tracked (piece-level only). Also the Scan returns parcel view's rule for which lines
     * get per-unit rows (UntrackedParcelUnits) — never re-derive it.
     */
    public static final String LINE_UNTRACKED_SQL =
        "NOT EXISTS (SELECT 1 FROM allocations a_ln WHERE a_ln.order_item_id = oi.id AND " +
        com.traceability.inventory.ShipmentLinkService.trackingAllocationSql("a_ln", "oi.order_id") + ") ";

    /**
     * Step 6a — how many units of an untracked order line a request can still take: the line's
     * quantity, capped by the Shopify REST {@code current_quantity} when the stored line has one
     * (Shopify-side removals / refunds), minus units already in a request that isn't released
     * (awaiting, arrived or done — a unit that came back is not returnable again).
     */
    public static final String UNTRACKED_CAP_SQL =
        "(CASE WHEN (oi.raw->>'current_quantity') ~ '^[0-9]+$' " +
        "      THEN LEAST(oi.quantity, (oi.raw->>'current_quantity')::int) ELSE oi.quantity END)";

    private static final String UNTRACKED_TAKEN_SQL =
        "(SELECT COUNT(*) FROM return_request_items rri WHERE rri.order_item_id = oi.id " +
        "   AND rri.tenant_id = oi.tenant_id AND rri.item_status <> 'not_coming')";

    /**
     * Step 6a — the order's untracked lines, one per order line (the same variant can also be
     * a tracked line on a mixed order, so the key is orderItemId). Same title / image sources as
     * tracked lines. Only these lines carry orderItemId / tracked:false.
     */
    private List<Map<String, Object>> untrackedLines(UUID tenantId, UUID orderId) {
        return jdbc.query(
            "SELECT oi.id AS order_item_id, v.id AS variant_id, pr.title AS product_title, v.title AS variant_title, " +
            "       pr.image_url, v.non_returnable, " + UNTRACKED_CAP_SQL + " AS cap, " + UNTRACKED_TAKEN_SQL + " AS taken " +
            "FROM order_items oi " +
            "JOIN variants v  ON v.id  = oi.variant_id " +
            "JOIN products pr ON pr.id = v.product_id " +
            "WHERE oi.tenant_id = ? AND oi.order_id = ? AND " + LINE_UNTRACKED_SQL +
            "ORDER BY pr.title, v.title, oi.id",
            (rs, i) -> {
                boolean nonReturnable = rs.getBoolean("non_returnable");
                int cap = Math.max(0, rs.getInt("cap"));
                int free = Math.max(0, cap - rs.getInt("taken"));
                Map<String, Object> line = new LinkedHashMap<>();
                line.put("orderItemId",        rs.getObject("order_item_id", UUID.class).toString());
                line.put("tracked",            false);
                line.put("variantId",          rs.getObject("variant_id", UUID.class).toString());
                line.put("productTitle",       rs.getString("product_title"));
                line.put("variantTitle",       rs.getString("variant_title"));
                line.put("imageUrl",           rs.getString("image_url"));
                line.put("deliveredQuantity",  cap);
                line.put("returnableQuantity", nonReturnable ? 0 : free);
                line.put("nonReturnable",      nonReturnable);
                return line;
            },
            tenantId, orderId);
    }

    // ── Step 4b: customer submission ─────────────────────────────────────────────

    public enum SubmitOutcome { CREATED, UNAUTHORIZED, INVALID, CONFLICT }

    /**
     * A tracked line (variantId — today's shape, orderItemId null) or, Step 6a, an untracked
     * order line (orderItemId; variantId optional and, when sent, must be that line's variant).
     */
    /**
     * One submitted line. {@code replacementVariantId} (2026-12-01, multi-item exchanges): the line's own replacement;
     * a single-line exchange may still send it once on the request ({@link SubmitRequest#replacementVariantId}).
     */
    public record SubmitLine(UUID variantId, Integer quantity, String reasonCode, UUID orderItemId, List<UUID> photoIds,
                             UUID replacementVariantId) {
        public SubmitLine(UUID variantId, Integer quantity, String reasonCode, UUID orderItemId, List<UUID> photoIds) {
            this(variantId, quantity, reasonCode, orderItemId, photoIds, null);
        }
        public SubmitLine(UUID variantId, Integer quantity, String reasonCode, UUID orderItemId) {
            this(variantId, quantity, reasonCode, orderItemId, List.of());
        }
        public SubmitLine(UUID variantId, Integer quantity, String reasonCode) {
            this(variantId, quantity, reasonCode, null);
        }
        /** P3: never null. */
        public List<UUID> photos() { return photoIds == null ? List.of() : photoIds; }
    }

    /**
     * districtId: the chosen pickup area — required when lookup offered one, ignored otherwise.
     * Step 5b: mode 'exchange' (default 'refund') with replacementVariantId and refundFallbackOk.
     */
    public record SubmitRequest(List<SubmitLine> lines, String email, String note, String districtId,
                                String mode, UUID replacementVariantId, Boolean refundFallbackOk,
                                String addressSource, CustomAddress customAddress,
                                String refundMethod, com.fasterxml.jackson.databind.JsonNode refundDetails) {
        /** The V117 shape (no refund method — P2). */
        public SubmitRequest(List<SubmitLine> lines, String email, String note, String districtId,
                             String mode, UUID replacementVariantId, Boolean refundFallbackOk,
                             String addressSource, CustomAddress customAddress) {
            this(lines, email, note, districtId, mode, replacementVariantId, refundFallbackOk, addressSource,
                customAddress, null, null);
        }
        public SubmitRequest(List<SubmitLine> lines, String email, String note, String districtId,
                             String mode, UUID replacementVariantId, Boolean refundFallbackOk) {
            this(lines, email, note, districtId, mode, replacementVariantId, refundFallbackOk, null, null);
        }
        public SubmitRequest(List<SubmitLine> lines, String email, String note, String districtId) {
            this(lines, email, note, districtId, null, null, null);
        }
        public SubmitRequest(List<SubmitLine> lines, String email, String note) {
            this(lines, email, note, null);
        }
        boolean exchange() { return "exchange".equals(mode); }
        boolean customAddressChosen() { return "custom".equals(addressSource); }
    }

    /**
     * V117 — a different pickup address typed by the customer: the city and area (validated
     * against bosta_districts like the order's area) plus the street (required, more than 5
     * characters) and optional landmark (secondLine), building, floor and apartment. PII —
     * never logged, never returned by a public endpoint.
     */
    public record CustomAddress(String cityId, String districtId, String firstLine, String secondLine,
                                String buildingNumber, String floor, String apartment) {}

    static final int CUSTOM_LINE_MAX = 250;
    static final int CUSTOM_SHORT_MAX = 20;

    public record SubmitResult(SubmitOutcome outcome, Map<String, Object> body) {}

    static final int NOTE_MAX = 300;
    private static final java.util.regex.Pattern EMAIL =
        java.util.regex.Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
    private static final String ACTIVE_PIECE_INDEX = "return_request_items_one_active_per_piece";
    /** Step 6a: the per-unit twin of ACTIVE_PIECE_INDEX (untracked order lines). */
    private static final String ACTIVE_UNIT_INDEX = "return_request_items_one_active_per_unit";

    /** Thrown inside the submission transaction to roll it back and answer 400. */
    /**
     * A refused submission / quote / add-items. {@code code} (2026-12-01, prod incident) says WHY — returned to the
     * portal beside the generic message (EN + AR copy per code); never carries a value the customer sent.
     */
    private static final class InvalidSubmission extends RuntimeException {
        final String code;
        InvalidSubmission(String code) { super(code, null, false, false); this.code = code; }
    }

    /** The 400 body's code: the reason, or REQUEST_UNREADABLE for a body that could not be read at all. */
    private static Map<String, Object> invalidBody(String code) {
        return Map.of("code", code);
    }

    /**
     * POST /api/v1/portal/{slug}/requests. Empty for an unknown/disabled slug.
     *
     * The lookup token must verify (signature, expiry) AND carry this slug's tenant; the order
     * it names is re-checked from scratch (not redacted, delivered within the window) — nothing
     * from the lookup response is trusted. Each line binds specific pieces: delivered pieces of
     * that variant on that order, not in an active request item, oldest first (created_at, id).
     * Request + items are one transaction; a concurrent submission that grabbed the same piece
     * trips the one-active-item-per-piece index → CONFLICT. Auto-approve tenants get
     * status 'approved' (decided_by NULL = system) in the same transaction.
     * Email, note and phone are never logged.
     */
    public Optional<SubmitResult> submit(String slug, String bearerToken, SubmitRequest req) {
        UUID tenantId = resolveTenant(slug);
        if (tenantId == null) return Optional.empty();
        Optional<PortalTokenService.Claims> claims = tokens.verify(bearerToken, tenantId);
        if (claims.isEmpty()) return Optional.of(new SubmitResult(SubmitOutcome.UNAUTHORIZED, null));
        UUID orderId = claims.get().orderId();
        // Returns portal fees F2: the paid prices may need a live Shopify read — resolved BEFORE the submit
        // transaction opens (never a call inside one). Null = no fee of this kind = nothing frozen.
        PortalAmounts.Prices prices = feePrices(tenantId, orderId, req);

        try {
            Map<String, Object> body = TenantContext.runAs(tenantId,
                () -> tx.execute(s -> submitInTenant(tenantId, orderId, req, prices)));
            // Step 4c-3: the transaction above has committed. An auto-approved request of a tenant
            // that books Bosta pickups gets its booking job now (the client never sees the id).
            UUID bookRequestId = (UUID) body.remove("_bookRequestId");
            if (bookRequestId != null && bookingScheduler != null) bookingScheduler.enqueue(bookRequestId, tenantId);
            // S5a: an auto-approved request's Shopify return (listed tenants only; the transaction has committed).
            UUID syncRequestId = (UUID) body.remove("_syncRequestId");
            if (syncRequestId != null && shopifyReturnSync != null) shopifyReturnSync.nudge(tenantId, syncRequestId);
            return Optional.of(new SubmitResult(SubmitOutcome.CREATED, body));
        } catch (InvalidSubmission e) {
            return Optional.of(new SubmitResult(SubmitOutcome.INVALID, invalidBody(e.code)));
        } catch (org.springframework.dao.DuplicateKeyException e) {
            // A concurrent submission took one of these pieces first (one active item per piece).
            if (String.valueOf(e.getMessage()).contains(ACTIVE_PIECE_INDEX)
                    || String.valueOf(e.getMessage()).contains(ACTIVE_UNIT_INDEX)) {
                return Optional.of(new SubmitResult(SubmitOutcome.CONFLICT, null));
            }
            throw e;
        }
    }

    public enum QuoteOutcome { OK, UNAUTHORIZED, INVALID }

    public record QuoteResult(QuoteOutcome outcome, Map<String, Object> body) {}

    /**
     * Returns portal fees F2 — POST /api/v1/portal/{slug}/quote: the fee and what is due for the customer's current
     * choices (the submit body's lines, reasons, mode and pickup area), through the same calculator and the same
     * prices as {@link #submit} — the amount shown before submit is the amount frozen at submit. Empty (404) when
     * fees are off or the slug is unknown; {applies:false} when no fee of this kind applies. Writes nothing.
     */
    public Optional<QuoteResult> quote(String slug, String bearerToken, SubmitRequest req) {
        if (!feesAnywhere()) return Optional.empty();
        UUID tenantId = resolveTenant(slug);
        if (tenantId == null || !feesOn(tenantId)) return Optional.empty();
        Optional<PortalTokenService.Claims> claims = tokens.verify(bearerToken, tenantId);
        if (claims.isEmpty()) return Optional.of(new QuoteResult(QuoteOutcome.UNAUTHORIZED, null));
        UUID orderId = claims.get().orderId();
        // V281: no refund quote while the store doesn't take returns.
        if (req != null && !req.exchange()
                && !Boolean.TRUE.equals(TenantContext.runAs(tenantId, () -> tx.execute(s -> refundsEnabled(tenantId))))) {
            return Optional.of(new QuoteResult(QuoteOutcome.INVALID, invalidBody("REFUNDS_NOT_OFFERED")));
        }
        if (req == null || req.lines() == null || req.lines().isEmpty()) {
            return Optional.of(new QuoteResult(QuoteOutcome.INVALID, invalidBody(req == null ? "REQUEST_UNREADABLE" : "ITEMS_INVALID")));
        }
        PortalAmounts.Prices prices = feePrices(tenantId, orderId, req);
        if (prices == null) return Optional.of(new QuoteResult(QuoteOutcome.OK, Map.of("applies", false)));
        try {
            return Optional.of(new QuoteResult(QuoteOutcome.OK, TenantContext.runAs(tenantId,
                () -> tx.execute(s -> quoteInTenant(tenantId, orderId, req, prices)))));
        } catch (InvalidSubmission e) {
            return Optional.of(new QuoteResult(QuoteOutcome.INVALID, invalidBody(e.code)));
        }
    }

    private Map<String, Object> quoteInTenant(UUID tenantId, UUID orderId, SubmitRequest req, PortalAmounts.Prices prices) {
        // The token's order, still delivered within the window. (No redaction re-check: the token was issued by a lookup
        // that checked it, a quote writes nothing, and submit re-checks everything from scratch.)
        if (deliveredWithinWindow(tenantId, orderId) == null) throw new InvalidSubmission("ORDER_NOT_ELIGIBLE");
        // 2026-12-01: an exchange is 1..10 lines (1 for another courier's order), each one unit.
        if (req.exchange() && req.lines().size() > (GenericPortalReturns.routeGeneric(jdbc, tenantId, orderId)
                ? 1 : com.traceability.integrations.bosta.BostaV2Client.EXCHANGE_MAX_ITEMS)) {
            throw new InvalidSubmission("EXCHANGE_TOO_MANY_ITEMS");
        }
        if (req.exchange() && req.lines().stream().anyMatch(l -> l == null || !Integer.valueOf(1).equals(l.quantity()))) {
            throw new InvalidSubmission("ITEMS_INVALID");
        }
        List<PortalAmounts.Item> items = new ArrayList<>();
        for (int i = 0; i < req.lines().size(); i++) {
            SubmitLine line = req.lines().get(i);
            if (line == null || line.quantity() == null || line.quantity() < 1 || line.quantity() > 100
                    || !REASON_CODES.contains(line.reasonCode())) {
                throw new InvalidSubmission("ITEMS_INVALID");
            }
            UUID variant = line.orderItemId() != null ? untrackedLineVariant(tenantId, orderId, line.orderItemId())
                                                      : line.variantId();
            if (variant == null) throw new InvalidSubmission("ITEMS_INVALID");
            for (int u = 0; u < line.quantity(); u++) {
                items.add(prices.item(String.valueOf(i), variant, line.orderItemId(), line.reasonCode()));
            }
        }
        boolean generic = GenericPortalReturns.routeGeneric(jdbc, tenantId, orderId);
        String[] area;
        if (generic) {
            area = new String[]{null, null};
        } else if (req.customAddressChosen()) {
            CustomAddress a = req.customAddress();
            if (a == null || a.cityId() == null) throw new InvalidSubmission("AREA_INVALID");
            area = new String[]{a.cityId().trim(), a.districtId() == null ? null : a.districtId().trim()};
        } else {
            Optional<PickupAreaService.CityAreas> offer = pickupOffer(tenantId, orderId);
            Optional<PickupAreaService.District> d = offer.flatMap(o -> o.find(req.districtId()));
            area = d.isPresent() ? new String[]{offer.get().cityId(), d.get().id()}
                                 : pickupAreas.storedDeliveryArea(tenantId, orderId);
        }
        List<Swap> swaps = null;
        if (req.exchange()) {
            swaps = new ArrayList<>();
            for (int i = 0; i < req.lines().size(); i++) {
                Swap swap = swapOf(tenantId, items.get(i).variantId(), lineReplacement(req, req.lines().get(i)));
                if (swap == null) throw new InvalidSubmission("REPLACEMENT_MISSING");
                // V248: the same item again only for a defect reason (ReplacementRule) — as submit refuses it.
                if (swap.replacement() && !ReplacementRule.defectReason(req.lines().get(i).reasonCode())) {
                    throw new InvalidSubmission("REPLACEMENT_NOT_ALLOWED");
                }
                swaps.add(swap);
            }
            long same = swaps.stream().filter(Swap::replacement).count();
            if (same != 0 && same != swaps.size()) throw new InvalidSubmission("EXCHANGE_MIXED_KINDS");
        }
        Priced priced = price(tenantId, feeKind(req), items, area, swaps);
        if (priced == null) return Map.of("applies", false);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("applies", true);
        body.putAll(priced.quote().toPortalJson());
        // F3: why this exchange can't be sent as quoted (absent when it can).
        if (priced.block() != null) body.put("blocked", priced.block());
        // F4: a Bosta exchange carries what the customer pays as COD — the portal says "pay the Bosta courier".
        // Not for another courier (G4: the store arranges it) or a pre-connect order (never a COD).
        if (req.exchange() && !generic && priced.quote().collect() != null && priced.quote().collect().signum() > 0
                && bostaCollects(tenantId, orderId)) {
            body.put("codBy", "bosta");
        }
        return body;
    }

    /** F4: the order's exchange is booked with Bosta (pickup booking on) and it isn't a pre-connect order. */
    private boolean bostaCollects(UUID tenantId, UUID orderId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT t.portal_pickup_booking AND EXISTS (SELECT 1 FROM merchant_orders mo WHERE mo.id = ? AND mo.tenant_id = t.id) " +
            "FROM tenants t WHERE t.id = ?", Boolean.class, orderId, tenantId));
    }

    public enum CatalogueOutcome { OK, UNAUTHORIZED, INVALID }

    public record CatalogueResult(CatalogueOutcome outcome, Map<String, Object> body) {}

    /**
     * Returns portal fees F3 — GET /api/v1/portal/{slug}/catalogue?variantId=…|orderItemId=…[&q=…]: what the token's order
     * line can be exchanged for when the store allows a different product (ExchangeCatalogue). Empty (404) when fees
     * are off or the store / order doesn't allow it. {blocked: approximate_price} when only today's catalogue price is
     * known for the item (a different product needs the price actually paid — same-product swaps stay open).
     * The paid price may need a live Shopify read: resolved with NO transaction open.
     */
    public Optional<CatalogueResult> catalogue(String slug, String bearerToken, UUID variantId, UUID orderItemId, String query) {
        if (!feesAnywhere()) return Optional.empty();
        UUID tenantId = resolveTenant(slug);
        if (tenantId == null || !feesOn(tenantId)) return Optional.empty();
        Optional<PortalTokenService.Claims> claims = tokens.verify(bearerToken, tenantId);
        if (claims.isEmpty()) return Optional.of(new CatalogueResult(CatalogueOutcome.UNAUTHORIZED, null));
        UUID orderId = claims.get().orderId();
        // The line's variant on this order, and whether this order may be exchanged for another product.
        Object[] line = TenantContext.runAs(tenantId, () -> tx.execute(s -> {
            if (!exchangesForOrder(tenantId, orderId) || !PortalAmounts.exchangePricing(jdbc, tenantId).anyProduct()) return null;
            UUID v = orderItemId != null ? untrackedLineVariant(tenantId, orderId, orderItemId)
                : variantId != null && Boolean.TRUE.equals(jdbc.queryForObject(
                    "SELECT EXISTS (SELECT 1 FROM order_items WHERE order_id = ? AND tenant_id = ? AND variant_id = ?)",
                    Boolean.class, orderId, tenantId, variantId)) ? variantId : null;
            return new Object[]{v};
        }));
        if (line == null) return Optional.empty();
        if (line[0] == null) return Optional.of(new CatalogueResult(CatalogueOutcome.INVALID, null));
        UUID original = (UUID) line[0];
        PortalAmounts.Item paid = PortalAmounts.Prices.of(paidPrices.resolve(tenantId, orderId))
            .item("0", original, orderItemId, null);
        if (paid.unitPrice() == null || !("stored".equals(paid.priceSource()) || "shopify".equals(paid.priceSource()))) {
            return Optional.of(new CatalogueResult(CatalogueOutcome.OK, Map.of("blocked", "approximate_price")));
        }
        List<Map<String, Object>> products = TenantContext.runAs(tenantId, () -> tx.execute(s ->
            new ExchangeCatalogue(jdbc).list(tenantId, original, paid.unitPrice(),
                PortalAmounts.exchangePricing(jdbc, tenantId), query)));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("paidPrice", paid.unitPrice().toPlainString());
        body.put("products", products);
        return Optional.of(new CatalogueResult(CatalogueOutcome.OK, body));
    }

    /** F3 — each exchange option of each line gets its variant's current price ("price", null when unpriced). */
    @SuppressWarnings("unchecked")
    private void addOptionPrices(UUID tenantId, List<Map<String, Object>> lines) {
        Map<String, java.math.BigDecimal> price = new HashMap<>();
        jdbc.query("SELECT v.id, v.price FROM variants v WHERE v.tenant_id = ?",
            (org.springframework.jdbc.core.RowCallbackHandler) rs ->
                price.put(rs.getString("id"), rs.getBigDecimal("price")), tenantId);
        for (Map<String, Object> line : lines) {
            Object opts = line.get("exchangeOptions");
            if (!(opts instanceof List<?> list)) continue;
            for (Object o : list) {
                if (!(o instanceof Map<?, ?>)) continue;
                Map<String, Object> m = (Map<String, Object>) o;
                java.math.BigDecimal p = price.get(String.valueOf(m.get("variantId")));
                m.put("price", p == null ? null : p.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString());
            }
        }
    }

    /** F3 — what an exchange swaps: same product or not, and the replacement's current price (null = unpriced). */
    private record Swap(UUID original, UUID replacementVariant, boolean sameProduct, java.math.BigDecimal replacementPrice) {
        /** V248: the same variant out as back — a defect replacement (ReplacementRule). */
        boolean replacement() { return ReplacementRule.sameItem(original, replacementVariant); }
    }

    /** F3 — null when the replacement isn't one of the tenant's variants. */
    private Swap swapOf(UUID tenantId, UUID originalVariant, UUID replacement) {
        if (originalVariant == null || replacement == null) return null;
        return jdbc.query(
            "SELECT r.product_id = o.product_id AS same, r.price FROM variants r JOIN variants o ON o.tenant_id = r.tenant_id " +
            "WHERE r.id = ? AND o.id = ? AND r.tenant_id = ?",
            (rs, i) -> new Swap(originalVariant, replacement, rs.getBoolean("same"), rs.getBigDecimal("price")),
            replacement, originalVariant, tenantId).stream().findFirst().orElse(null);
    }

    /** F3 — a priced submission: the quote, and why an exchange can't be sent as quoted (null = it can). */
    private record Priced(PortalAmounts.Quote quote, String block, List<PortalAmounts.Difference> lineDiffs) {}

    /**
     * F2 + F3 — prices a submission through THE calculator, or null when nothing applies (no fee rule on and no price
     * difference): a refund by its fee rule; an exchange by its fee rule AND, when it applies (a different product, or
     * the same product while free variant swaps are off), the price difference — then the exchange blocks are checked.
     */
    private Priced price(UUID tenantId, String kind, List<PortalAmounts.Item> items, String[] area, List<Swap> swaps) {
        Optional<PortalAmounts.Terms> terms = PortalAmounts.terms(jdbc, tenantId, kind, area[0], area[1]);
        java.util.Set<String> fault = PortalAmounts.merchantFaultReasons(jdbc, tenantId);
        if (swaps == null) {
            return terms.map(t -> new Priced(PortalAmounts.calculate(kind, t, fault, items, null), null, null)).orElse(null);
        }
        if (swaps.stream().allMatch(Swap::replacement)) {
            // V248 (Q2): a replacement NEVER has a price difference. Its fee only with "Charge fees on defect
            // replacements" on — then the merchant-fault waiver doesn't apply (the reason is always a defect one).
            if (!replacementFees(tenantId) || terms.isEmpty()) return null;
            PortalAmounts.Quote q = PortalAmounts.calculate("exchange", terms.get().withoutWaiver(), fault, items, null);
            return new Priced(q, PortalAmounts.exchangeBlock(PortalAmounts.exchangePricing(jdbc, tenantId),
                swaps.stream().map(x -> Boolean.TRUE).toList(), q, swaps.stream().map(x -> (PortalAmounts.Difference) null).toList()),
                null);
        }
        PortalAmounts.ExchangePricing pricing = PortalAmounts.exchangePricing(jdbc, tenantId);
        // 2026-12-01: each line's own difference (one line: exactly as before), summed into the request's one difference.
        List<PortalAmounts.Difference> lineDiffs = new ArrayList<>();
        for (int i = 0; i < swaps.size(); i++) {
            lineDiffs.add(pricing.difference(swaps.get(i).sameProduct(), items.get(i).unitPrice(), swaps.get(i).replacementPrice()));
        }
        PortalAmounts.Difference diff = PortalAmounts.Difference.combine(lineDiffs);
        if (terms.isEmpty() && diff == null) return null;
        PortalAmounts.Quote q = PortalAmounts.calculate("exchange", terms.orElse(null), fault, items, diff);
        return new Priced(q, PortalAmounts.exchangeBlock(pricing, swaps.stream().map(Swap::sameProduct).toList(), q, lineDiffs),
            lineDiffs);
    }

    /** V248 — "Charge fees on defect replacements" (default off). */
    private boolean replacementFees(UUID tenantId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT portal_replacement_fees FROM tenants WHERE id = ?", Boolean.class, tenantId));
    }

    /**
     * V248 — the submission asks for the same item again (one exchange line whose variant is the replacement); the
     * reason is checked by validExchange / quoteInTenant. Caller's transaction and tenant.
     */
    private boolean asksForSameItem(UUID tenantId, UUID orderId, SubmitRequest req) {
        if (!req.exchange() || req.lines() == null || req.lines().isEmpty()) return false;
        for (SubmitLine line : req.lines()) {
            if (line == null) return false;
            UUID variant = line.orderItemId() != null ? untrackedLineVariant(tenantId, orderId, line.orderItemId()) : line.variantId();
            if (!ReplacementRule.sameItem(variant, lineReplacement(req, line))) return false;
        }
        return true;
    }

    /** F2 — the fee kind of a submission (or quote): exchange when it asks for one, else refund. */
    private static String feeKind(SubmitRequest req) {
        return req != null && req.exchange() ? "exchange" : "refund";
    }

    /**
     * F2 — the order's paid prices when fees are on and the submission's kind has an enabled rule; null otherwise
     * (and on a malformed request: submit then answers as before). Runs with NO transaction open.
     */
    private PortalAmounts.Prices feePrices(UUID tenantId, UUID orderId, SubmitRequest req) {
        if (!feesOn(tenantId) || req == null) return null;
        // F3: an exchange is also priced when a price difference can apply (any product, or free swaps off).
        // V248: a replacement has no price difference — priced only for its fee, and only when the store charges it.
        Boolean on = TenantContext.runAs(tenantId,
            () -> tx.execute(s -> asksForSameItem(tenantId, orderId, req)
                ? replacementFees(tenantId) && PortalAmounts.ruleEnabled(jdbc, tenantId, "exchange")
                : PortalAmounts.ruleEnabled(jdbc, tenantId, feeKind(req))
                    || req.exchange() && PortalAmounts.exchangePricing(jdbc, tenantId).active()));
        if (!Boolean.TRUE.equals(on)) return null;
        return PortalAmounts.Prices.of(paidPrices.resolve(tenantId, orderId));
    }

    /** F2 — the fee's area: the pickup district the customer chose, else the order's stored delivery area. */
    private String[] feeArea(UUID tenantId, UUID orderId, boolean generic, Optional<PickupAreaService.CityAreas> offer,
                             PickupAreaService.District district) {
        if (generic) return new String[]{null, null};   // another courier: no Bosta area — the rule alone
        if (district != null) return new String[]{offer.get().cityId(), district.id()};
        return pickupAreas.storedDeliveryArea(tenantId, orderId);
    }

    private Map<String, Object> submitInTenant(UUID tenantId, UUID orderId, SubmitRequest req, PortalAmounts.Prices prices) {
        if (req == null) throw new InvalidSubmission("REQUEST_UNREADABLE");
        if (req.lines() == null || req.lines().isEmpty()) throw new InvalidSubmission("ITEMS_INVALID");
        // P3: 1–3 photos per line when the store requires them, at most 3 otherwise; no id twice.
        boolean requirePhotos = Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT portal_require_photos FROM tenants WHERE id = ?", Boolean.class, tenantId));
        Set<UUID> allPhotos = new HashSet<>();
        for (SubmitLine line : req.lines()) {
            if (line == null) throw new InvalidSubmission("ITEMS_INVALID");
            List<UUID> ids = line.photos();
            if (ids.size() > ReturnPhotos.MAX_PER_LINE || (requirePhotos && ids.isEmpty())) throw new InvalidSubmission("PHOTOS_INVALID");
            for (UUID id : ids) if (id == null || !allPhotos.add(id)) throw new InvalidSubmission("PHOTOS_INVALID");
        }
        String email = req.email() == null || req.email().isBlank() ? null : req.email().trim();
        String note  = req.note()  == null || req.note().isBlank()  ? null : req.note().trim();
        if (email != null && (email.length() > 254 || !EMAIL.matcher(email).matches())) throw new InvalidSubmission("EMAIL_INVALID");
        if (note != null && note.length() > NOTE_MAX) throw new InvalidSubmission("NOTE_TOO_LONG");

        // Re-check eligibility from scratch.
        List<Map<String, Object>> order = jdbc.queryForList(
            "SELECT id FROM orders WHERE id = ? AND tenant_id = ? AND pii_redacted_at IS NULL",
            orderId, tenantId);
        if (order.isEmpty() || deliveredWithinWindow(tenantId, orderId) == null) throw new InvalidSubmission("ORDER_NOT_ELIGIBLE");
        if (req.mode() != null && !"refund".equals(req.mode()) && !req.exchange()) throw new InvalidSubmission("ITEMS_INVALID");
        // V281: the store doesn't take returns — only an exchange may be requested (requests already open are untouched).
        boolean refundsOn = refundsEnabled(tenantId);
        if (!req.exchange() && !refundsOn) throw new InvalidSubmission("REFUNDS_NOT_OFFERED");
        // Non-Bosta couriers G4a / G4b: no Bosta pickup address for an order shipped with another courier — the
        // merchant books the pickup (and, for an exchange, the replacement's delivery) with their courier.
        boolean generic = GenericPortalReturns.routeGeneric(jdbc, tenantId, orderId);
        if (generic && req.customAddressChosen()) throw new InvalidSubmission("AREA_INVALID");
        // 2026-12-01: every line's replacement (one line before); null for a refund.
        List<UUID> replacements = req.exchange() ? validExchanges(tenantId, orderId, req) : null;
        UUID replacement = replacements == null ? null : replacements.get(0);
        Map<SubmitLine, UUID> replacementOf = new IdentityHashMap<>();
        if (replacements != null) for (int i = 0; i < req.lines().size(); i++) replacementOf.put(req.lines().get(i), replacements.get(i));
        // V248: the same item again (validExchanges allowed it only for a defect reason) — a replacement.
        boolean sameItem = replacement != null && asksForSameItem(tenantId, orderId, req);

        List<Object[]> items = bindItems(tenantId, orderId, req.lines());

        // Step 4c-2: the pickup area, re-derived from scratch (never trusted from the lookup).
        // V117: or the city + area of a different address the customer typed.
        if (req.addressSource() != null && !"order".equals(req.addressSource()) && !req.customAddressChosen()) {
            throw new InvalidSubmission("AREA_INVALID");
        }
        Optional<PickupAreaService.CityAreas> offer = generic ? Optional.empty() : req.customAddressChosen()
            ? customAddressArea(tenantId, req, replacement != null) : pickupOffer(tenantId, orderId);
        CustomAddress custom = req.customAddressChosen() ? cleanCustomAddress(req.customAddress()) : null;
        PickupAreaService.District district = null;
        if (custom != null) {
            // Already filtered to pickup (and, for an exchange, drop-off) available districts.
            district = offer.get().find(custom.districtId()).orElseThrow(() -> new InvalidSubmission("AREA_INVALID"));
        } else if (offer.isPresent()) {
            // 2026-11-08: Bosta's live API needs a district on a pickup (RR-CM5NYQ) — a district is always required here,
            // even when the original delivery had none (the portal then asks, pre-selecting its guess).
            // "Same address": the original delivery's own district when it is known and offered (the portal sends
            // it, no picker), else the one the customer chose.
            district = offer.get().find(req.districtId()).orElseThrow(() -> new InvalidSubmission("AREA_INVALID"));
            // Step 5c: an exchange courier delivers and collects — the district must allow both.
            if (replacement != null && !pickupAreas.exchangeDistrictIds(offer.get().cityId()).contains(district.id())) {
                throw new InvalidSubmission("AREA_INVALID");
            }
        }

        // P2: the refund method — asked (and then required) only when the store offers methods AND owes the
        // customer: a refund, or an exchange that leaves the customer owed money (2026-11-07 — no longer for an
        // exchange only because the refund fallback is ticked: RR-LR48WZ stored instapay on a collect-280 exchange).
        // Re-checked against the tenant's methods NOW; anything sent when it wasn't asked is refused.
        // Returns portal fees F2 / F3: priced through THE calculator now (the quote the customer saw); an exchange the
        // pricing refuses (approximate price for another product, a cap, the COD limit) is the generic invalid 400.
        Priced priced = null;
        if (prices != null) {
            List<PortalAmounts.Item> feeItems = new ArrayList<>();
            for (int i = 0; i < items.size(); i++) {
                Object[] it = items.get(i);
                feeItems.add(prices.item(String.valueOf(i), (UUID) it[1], (UUID) it[3], (String) it[2]));
            }
            List<Swap> swaps = null;
            if (replacement != null) {
                swaps = new ArrayList<>();
                for (Object[] it : items) swaps.add(swapOf(tenantId, (UUID) it[1], replacementOf.get((SubmitLine) it[5])));
                if (swaps.contains(null)) throw new InvalidSubmission("REPLACEMENT_MISSING");
            }
            priced = price(tenantId, feeKind(req), feeItems, feeArea(tenantId, orderId, generic, offer, district), swaps);
            if (priced != null && priced.block() != null) throw new InvalidSubmission("EXCHANGE_PRICE_BLOCKED");
        }
        // F3: an exchange that leaves the customer owed money asks how to pay them back (the store's methods).
        boolean owed = priced != null && priced.quote().customerOwed().signum() > 0;
        RefundDetails refund = refundChoice(tenantId, req, replacement != null, owed);

        // Step 5b: exchanges always wait for the merchant — auto-approve applies to refunds only.
        boolean autoApprove = replacement == null && Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT portal_auto_approve FROM tenants WHERE id = ?", Boolean.class, tenantId));
        String reference = newReference(tenantId);
        UUID requestId = UUID.randomUUID();   // P2: the refund details' associated data needs it first
        jdbc.update(
            "INSERT INTO return_requests (id, tenant_id, order_id, type, status, reference, customer_email, customer_note, " +
            "    decided_at, pickup_city_id, pickup_city_name, pickup_district_id, pickup_district_name, " +
            "    pickup_district_name_ar, refund_fallback_ok, pickup_address_source, custom_first_line, " +
            "    custom_second_line, custom_building_number, custom_floor, custom_apartment, refund_method, " +
            "    refund_details_encrypted, refund_details_hint, exchange_kind) " +
            "VALUES (?, ?, ?, ?, ?::return_request_status, ?, ?, ?, CASE WHEN ? THEN now() END, ?, ?, ?, ?, ?, ?, " +
            "        ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            requestId, tenantId, orderId, replacement == null ? "refund" : "exchange",
            autoApprove ? "approved" : "requested", reference, email, note, autoApprove,
            offer.isPresent() ? offer.get().cityId() : null,
            offer.isPresent() ? offer.get().cityName() : null,
            district == null ? null : district.id(),
            district == null ? null : district.name(),
            district == null ? null : district.nameAr(),
            // V281: no refund fallback while the store doesn't take returns (stored false).
            replacement != null && refundsOn && Boolean.TRUE.equals(req.refundFallbackOk()),
            custom == null ? "order" : "custom",
            custom == null ? null : custom.firstLine(),
            custom == null ? null : custom.secondLine(),
            custom == null ? null : custom.buildingNumber(),
            custom == null ? null : custom.floor(),
            custom == null ? null : custom.apartment(),
            refund == null ? null : refund.method(),
            refund == null || !refund.hasDetails() ? null
                : cipher().encrypt(tenantId, requestId, refund.toJson(refundMapper)),
            refund == null ? null : refund.hint(),
            sameItem ? ReplacementRule.KIND_REPLACEMENT : ReplacementRule.KIND_SWAP);
        // R4 (V287): a held exchange — its return + exchange line are created in Shopify now and the replacement is put
        // aside at the Traced Main location; Traced counts it as committed from this moment. Switch off / store
        // without the three write scopes / tenant not listed → not held (exactly as before R4).
        boolean held = replacement != null && shopifyReturnSync != null
            && ShopifyExchangeHoldService.decide(jdbc, tenantId, orderId, shopifyReturnSync.listed(tenantId));
        if (held) {
            jdbc.update("UPDATE return_requests SET shopify_exchange_hold = true WHERE id = ? AND tenant_id = ?",
                requestId, tenantId);
        }
        // P3: a line's photos attach to the request + the line's FIRST item row.
        Map<SubmitLine, UUID> firstItem = new IdentityHashMap<>();
        List<String> itemIds = new ArrayList<>();
        for (Object[] it : items) {
            UUID itemId = jdbc.queryForObject(
                "INSERT INTO return_request_items (tenant_id, request_id, piece_id, variant_id, reason_code, " +
                "    replacement_variant_id, order_item_id, unit_no) VALUES (?, ?, ?, ?, ?, ?, ?, ?) RETURNING id",
                UUID.class, tenantId, requestId, it[0], it[1], it[2], replacementOf.get((SubmitLine) it[5]), it[3], it[4]);
            firstItem.putIfAbsent((SubmitLine) it[5], itemId);
            itemIds.add(itemId.toString());
        }
        // Returns portal fees F2: the amounts are frozen now, with this submission — settings changed later never
        // rewrite them. Only when the kind's rule is (still) on; no rule = no row = exactly as before.
        if (priced != null) {
            List<UUID> lineReplacements = new ArrayList<>();
            for (Object[] it : items) lineReplacements.add(replacementOf.get((SubmitLine) it[5]));
            PortalAmounts.freeze(jdbc, tenantId, requestId, priced.quote().rekey(itemIds),
                replacement == null ? null : lineReplacements, priced.lineDiffs());
        }
        ReturnPhotos photos = new ReturnPhotos(jdbc);
        for (SubmitLine line : req.lines()) {
            List<UUID> ids = line.photos();
            if (ids.isEmpty()) continue;
            UUID itemId = firstItem.get(line);
            // Only this order's unclaimed, unexpired uploads — anything else rolls the submission back.
            if (itemId == null || photos.claim(tenantId, orderId, requestId, itemId, ids) != ids.size()) {
                throw new InvalidSubmission("PHOTOS_INVALID");
            }
        }
        requests.event(tenantId, requestId, "requested", null, replacement == null
            ? ReturnRequestLifecycle.meta("items", items.size())
            : sameItem
                ? ReturnRequestLifecycle.meta("items", items.size(), "type", "exchange",
                    "replacement_variant_id", replacement.toString(), "exchange_kind", ReplacementRule.KIND_REPLACEMENT)
                : ReturnRequestLifecycle.meta("items", items.size(), "type", "exchange",
                    "replacement_variant_id", replacement.toString()));
        // (A multi-item exchange's other replacements are on its items; the event keeps its pre-2026-12-01 shape.)
        if (autoApprove) {
            requests.event(tenantId, requestId, "approved", null, ReturnRequestLifecycle.meta("auto", true));
            // G4a: approved on an order shipped with another courier → the merchant books it ('manual'); no job.
            if (generic) ReturnRequestService.markManual(jdbc, tenantId, requestId, orderId);
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("reference", reference);
        body.put("status", autoApprove ? "approved" : "requested");
        if (autoApprove && !generic && Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT portal_pickup_booking FROM tenants WHERE id = ?", Boolean.class, tenantId))) {
            body.put("_bookRequestId", requestId);   // internal — removed before the response
        }
        if (autoApprove || held) body.put("_syncRequestId", requestId);   // internal — removed before the response
        return body;
    }

    /**
     * P2 — the customer's refund choice, or null when it isn't asked. Asked when the tenant offers
     * at least one method AND the store owes the customer: a refund, or an exchange with customer_owed &gt; 0
     * (2026-11-07: the refund fallback alone no longer asks); then the
     * method must be one the tenant offers right now and its details must pass RefundDetails.
     * A method sent when it isn't asked is refused (never store details we didn't ask for).
     */
    private RefundDetails refundChoice(UUID tenantId, SubmitRequest req, boolean exchange, boolean owed) {
        List<String> offered = PortalSettingsService.textArray(jdbc.queryForObject(
            "SELECT portal_refund_methods FROM tenants WHERE id = ?", Object.class, tenantId));
        boolean asked = !offered.isEmpty() && (!exchange || owed);
        if (!asked) {
            if (req.refundMethod() != null || req.refundDetails() != null) throw new InvalidSubmission("REFUND_METHOD_INVALID");
            return null;
        }
        if (req.refundMethod() == null || !offered.contains(req.refundMethod())) throw new InvalidSubmission("REFUND_METHOD_INVALID");
        return RefundDetails.parse(req.refundMethod(), req.refundDetails()).orElseThrow(() -> new InvalidSubmission("REFUND_DETAILS_INVALID"));
    }

    private RefundDetailsCipher cipher() {
        if (refundCipher == null) throw new IllegalStateException("RefundDetailsCipher not wired");
        return refundCipher;
    }

    /**
     * V117 — the chosen city's areas for a different address: only when the store books Bosta
     * pickups; pickup-available districts, and for an exchange also drop-off-available (the same
     * rule as the order's area). An unknown city, or a city with none, is invalid.
     */
    private Optional<PickupAreaService.CityAreas> customAddressArea(UUID tenantId, SubmitRequest req, boolean exchange) {
        CustomAddress a = req.customAddress();
        if (a == null || a.cityId() == null || a.districtId() == null) throw new InvalidSubmission("AREA_INVALID");
        boolean booking = Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT portal_pickup_booking FROM tenants WHERE id = ?", Boolean.class, tenantId));
        if (!booking) throw new InvalidSubmission("AREA_INVALID");
        Optional<PickupAreaService.CityAreas> areas = pickupAreas.forCity(a.cityId().trim(), null, exchange);
        if (areas.isEmpty()) throw new InvalidSubmission("AREA_INVALID");
        return areas;
    }

    /** V117 — trimmed, blanks to null; street required and longer than 5 characters; length caps. */
    private static CustomAddress cleanCustomAddress(CustomAddress a) {
        String first = blankToNull(a.firstLine());
        if (first == null || first.length() <= 5 || first.length() > CUSTOM_LINE_MAX) throw new InvalidSubmission("ADDRESS_INVALID");
        String second = blankToNull(a.secondLine());
        String building = blankToNull(a.buildingNumber());
        String floor = blankToNull(a.floor());
        String apartment = blankToNull(a.apartment());
        if (second != null && second.length() > CUSTOM_LINE_MAX) throw new InvalidSubmission("ADDRESS_INVALID");
        for (String shortField : new String[]{building, floor, apartment}) {
            if (shortField != null && shortField.length() > CUSTOM_SHORT_MAX) throw new InvalidSubmission("ADDRESS_INVALID");
        }
        return new CustomAddress(a.cityId().trim(), a.districtId().trim(), first, second, building, floor, apartment);
    }

    private static String blankToNull(String s) {
        if (s == null) return null;
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }

    /**
     * Step 5b — an exchange submission: the store offers exchanges; exactly one line of
     * quantity 1; a replacement variant that is a DIFFERENT variant of the SAME, ACTIVE product and is in
     * stock now (VariantStockService, recomputed here — never trusted from lookup). Returns the
     * replacement variant id; anything else is the generic invalid-submission 400.
     * V248: the SAME variant is allowed only for a defect reason (ReplacementRule) — a replacement.
     */
    /**
     * Merge exchange requests S2 (2026-12-01) — the exchange's lines and their replacements, validated: 1 line, or up
     * to {@link com.traceability.integrations.bosta.BostaV2Client#EXCHANGE_MAX_ITEMS} on an order Bosta exchanges (one
     * line for an order shipped with another courier — G4b stays single-item); each line ONE unit with its own
     * replacement (a single line may send it on the request); the same item again only for a defect reason, and either
     * every line asks for the same item again (a defect replacement) or none does; every replacement product active and
     * in stock for as many units as are asked. Returns the replacement of each line, in line order.
     */
    private List<UUID> validExchanges(UUID tenantId, UUID orderId, SubmitRequest req) {
        if (!exchangesForOrder(tenantId, orderId)) throw new InvalidSubmission("EXCHANGE_NOT_OFFERED");
        int max = GenericPortalReturns.routeGeneric(jdbc, tenantId, orderId)
            ? 1 : com.traceability.integrations.bosta.BostaV2Client.EXCHANGE_MAX_ITEMS;
        if (req.lines().isEmpty() || req.lines().size() > max) throw new InvalidSubmission("EXCHANGE_TOO_MANY_ITEMS");
        List<UUID> replacements = new ArrayList<>();
        int sameItems = 0;
        for (SubmitLine line : req.lines()) {
            UUID replacement = lineReplacement(req, line);
            // Step 6a: the exchanged unit may be an untracked order line — its variant is the line's.
            UUID lineVariant = line == null ? null
                : line.orderItemId() != null ? untrackedLineVariant(tenantId, orderId, line.orderItemId()) : line.variantId();
            if (line == null || lineVariant == null || line.quantity() == null || line.quantity() != 1) {
                throw new InvalidSubmission("ITEMS_INVALID");
            }
            if (replacement == null) throw new InvalidSubmission("REPLACEMENT_MISSING");
            if (replacement.equals(lineVariant) && !ReplacementRule.defectReason(line.reasonCode())) {
                throw new InvalidSubmission("REPLACEMENT_NOT_ALLOWED");
            }
            if (replacement.equals(lineVariant)) sameItems++;
            Boolean sameProduct = jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM variants r JOIN variants o ON o.product_id = r.product_id " +
                "               JOIN products p ON p.id = r.product_id AND p.tenant_id = r.tenant_id " +
                "               WHERE r.id = ? AND o.id = ? AND r.tenant_id = ? AND o.tenant_id = ? " +
                "                 AND p.status = 'active')",
                Boolean.class, replacement, lineVariant, tenantId, tenantId);
            // F3: another product only when fees are on and the store allows it — an ACTIVE product, a priced variant.
            // (The price paid is checked by the pricing: only an approximate price → refused.)
            if (!Boolean.TRUE.equals(sameProduct) && !(feesOn(tenantId) && PortalAmounts.exchangePricing(jdbc, tenantId).anyProduct()
                    && Boolean.TRUE.equals(jdbc.queryForObject(
                        "SELECT EXISTS (SELECT 1 FROM variants r JOIN products p ON p.id = r.product_id AND p.tenant_id = r.tenant_id " +
                        "               WHERE r.id = ? AND r.tenant_id = ? AND p.status = 'active' AND r.price IS NOT NULL)",
                        Boolean.class, replacement, tenantId)))) {
                throw new InvalidSubmission("REPLACEMENT_NOT_ALLOWED");
            }
            replacements.add(replacement);
        }
        // A defect replacement and a swap never share one request (exchange_kind is the request's).
        if (sameItems != 0 && sameItems != replacements.size()) throw new InvalidSubmission("EXCHANGE_MIXED_KINDS");
        // R4: first come, first served on the last unit — the stock decision is serialised per replacement variant.
        ShopifyExchangeHoldService.lockVariants(jdbc, tenantId, replacements);
        if (!ReturnRequestService.replacementsInStock(jdbc, replacements)) throw new InvalidSubmission("REPLACEMENT_OUT_OF_STOCK");
        return replacements;
    }

    /** A line's replacement: its own, else (a single line only) the request's. */
    private static UUID lineReplacement(SubmitRequest req, SubmitLine line) {
        if (line == null) return null;
        if (line.replacementVariantId() != null) return line.replacementVariantId();
        return req.lines().size() == 1 ? req.replacementVariantId() : null;
    }

    /**
     * Binds each line to specific units: delivered pieces of that variant on that order not in an active request item,
     * oldest first (created_at, id); an untracked order line binds unit numbers instead (Step 6a). One Object[] per
     * unit: {pieceId, variantId, reason, orderItemId, unitNo, line}. Shared by submit and "add another item".
     */
    private List<Object[]> bindItems(UUID tenantId, UUID orderId, List<SubmitLine> lines) {
        // Bind pieces line by line (the same variant may appear on two lines with different reasons).
        // Step 6a: an untracked order line binds unit numbers instead (one item row per unit).
        Set<String> bound = new HashSet<>();
        Map<UUID, Set<Integer>> boundUnits = new HashMap<>();
        List<Object[]> items = new ArrayList<>();
        for (SubmitLine line : lines) {
            if (line == null || line.quantity() == null || line.quantity() < 1
                    || !REASON_CODES.contains(line.reasonCode())) {
                throw new InvalidSubmission("ITEMS_INVALID");
            }
            if (line.orderItemId() != null) {
                bindUntrackedUnits(tenantId, orderId, line, boundUnits, items);
                continue;
            }
            if (line.variantId() == null) throw new InvalidSubmission("ITEMS_INVALID");
            List<String> free = jdbc.queryForList(
                "SELECT p.id FROM pieces p JOIN variants v ON v.id = p.variant_id " +
                "WHERE p.tenant_id = ? AND p.current_order_id = ? AND p.variant_id = ? " +
                "  AND p.status = 'delivered'::piece_status AND v.non_returnable = false " +
                "  AND NOT EXISTS (SELECT 1 FROM return_request_items rri " +
                "                  WHERE rri.piece_id = p.id AND rri.tenant_id = p.tenant_id AND rri.active) " +
                "ORDER BY p.created_at, p.id",
                String.class, tenantId, orderId, line.variantId());
            free.removeAll(bound);
            if (free.size() < line.quantity()) throw new InvalidSubmission("ITEM_NOT_AVAILABLE");
            for (String pieceId : free.subList(0, line.quantity())) {
                bound.add(pieceId);
                items.add(new Object[]{pieceId, line.variantId(), line.reasonCode(), null, null, line});
            }
        }

        return items;
    }

    /**
     * S2 — the order's exchange the customer can still add to: requested (the merchant hasn't decided), not booked, not
     * merged, room for another item. Its items as product / variant names only (no PII). Null when none.
     */
    private Map<String, Object> openExchange(UUID tenantId, UUID orderId) {
        Map<String, Object> rq = jdbc.queryForList(
            "SELECT rr.id, rr.reference, rr.exchange_kind FROM return_requests rr " +
            "WHERE rr.tenant_id = ? AND rr.order_id = ? AND rr.type = 'exchange' AND rr.status = 'requested' " +
            "  AND rr.booking_status IS NULL AND rr.merged_into_request_id IS NULL " +
            "ORDER BY rr.created_at DESC, rr.id DESC LIMIT 1", tenantId, orderId).stream().findFirst().orElse(null);
        if (rq == null) return null;
        List<Map<String, Object>> items = jdbc.queryForList(
            "SELECT pr.title AS \"productTitle\", v.title AS \"variantTitle\", rpr.title AS \"replacementProductTitle\", " +
            "       rv.title AS \"replacementVariantTitle\" " +
            "FROM return_request_items i JOIN variants v ON v.id = i.variant_id JOIN products pr ON pr.id = v.product_id " +
            "LEFT JOIN variants rv ON rv.id = i.replacement_variant_id LEFT JOIN products rpr ON rpr.id = rv.product_id " +
            "WHERE i.request_id = ? AND i.tenant_id = ? AND i.active ORDER BY i.created_at, i.id", rq.get("id"), tenantId);
        if (items.size() >= com.traceability.integrations.bosta.BostaV2Client.EXCHANGE_MAX_ITEMS) return null;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("reference", rq.get("reference"));
        m.put("items", items);
        if (ReplacementRule.KIND_REPLACEMENT.equals(rq.get("exchange_kind"))) m.put("exchangeKind", ReplacementRule.KIND_REPLACEMENT);
        return m;
    }

    public enum AddItemsOutcome { OK, UNAUTHORIZED, INVALID, ALREADY_DECIDED, CONFLICT }

    public record AddItemsResult(AddItemsOutcome outcome, Map<String, Object> body) {}

    /** Thrown inside the add-items transaction: the request is no longer open to additions (decided / booked / merged). */
    private static final class AlreadyDecided extends RuntimeException {
        AlreadyDecided() { super(null, null, false, false); }
    }

    /**
     * S2 — POST /api/v1/portal/{slug}/requests/{reference}/items: another item (or several) for the customer's open
     * exchange, instead of a second request. The token's order must hold that request, still requested and not booked
     * (else ALREADY_DECIDED — the portal then offers a NEW request, flagged for the merchant); a Bosta-exchanged order
     * only; at most 10 items in all. Each new line is validated, bound and priced exactly as at submit; the request's
     * amounts are recalculated for every item now on it (the same calculator); an {@code item_added} event. No new
     * reference. Empty for an unknown slug. Paid prices are resolved before the transaction opens.
     */
    public Optional<AddItemsResult> addItems(String slug, String bearerToken, String reference, SubmitRequest req) {
        UUID tenantId = resolveTenant(slug);
        if (tenantId == null) return Optional.empty();
        Optional<PortalTokenService.Claims> claims = tokens.verify(bearerToken, tenantId);
        if (claims.isEmpty()) return Optional.of(new AddItemsResult(AddItemsOutcome.UNAUTHORIZED, null));
        UUID orderId = claims.get().orderId();
        if (req == null || req.lines() == null || req.lines().isEmpty() || reference == null) {
            return Optional.of(new AddItemsResult(AddItemsOutcome.INVALID, invalidBody(req == null ? "REQUEST_UNREADABLE" : "ITEMS_INVALID")));
        }
        SubmitRequest asExchange = new SubmitRequest(req.lines(), null, null, null, "exchange", null, null, null, null);
        PortalAmounts.Prices prices = feePrices(tenantId, orderId, asExchange);
        try {
            Map<String, Object> body = TenantContext.runAs(tenantId,
                () -> tx.execute(s -> addItemsInTenant(tenantId, orderId, reference.trim(), asExchange, prices)));
            return Optional.of(new AddItemsResult(AddItemsOutcome.OK, body));
        } catch (InvalidSubmission e) {
            return Optional.of(new AddItemsResult(AddItemsOutcome.INVALID, invalidBody(e.code)));
        } catch (AlreadyDecided e) {
            return Optional.of(new AddItemsResult(AddItemsOutcome.ALREADY_DECIDED, Map.of("code", "REQUEST_ALREADY_DECIDED")));
        } catch (org.springframework.dao.DuplicateKeyException e) {
            if (String.valueOf(e.getMessage()).contains(ACTIVE_PIECE_INDEX)
                    || String.valueOf(e.getMessage()).contains(ACTIVE_UNIT_INDEX)) {
                return Optional.of(new AddItemsResult(AddItemsOutcome.CONFLICT, null));
            }
            throw e;
        }
    }

    private Map<String, Object> addItemsInTenant(UUID tenantId, UUID orderId, String reference, SubmitRequest req,
                                                 PortalAmounts.Prices prices) {
        Map<String, Object> rq = jdbc.queryForList(
            "SELECT rr.id, rr.status::text AS status, rr.type, rr.booking_status, rr.merged_into_request_id, rr.exchange_kind, " +
            "       rr.pickup_city_id, rr.pickup_district_id " +
            "FROM return_requests rr WHERE rr.tenant_id = ? AND rr.order_id = ? AND rr.reference = ? FOR UPDATE",
            tenantId, orderId, reference).stream().findFirst().orElse(null);
        if (rq == null || !"exchange".equals(rq.get("type"))) throw new InvalidSubmission("ITEMS_INVALID");
        if (!"requested".equals(rq.get("status")) || rq.get("booking_status") != null || rq.get("merged_into_request_id") != null) {
            throw new AlreadyDecided();
        }
        UUID requestId = (UUID) rq.get("id");
        if (deliveredWithinWindow(tenantId, orderId) == null) throw new InvalidSubmission("ORDER_NOT_ELIGIBLE");
        if (GenericPortalReturns.routeGeneric(jdbc, tenantId, orderId)) throw new InvalidSubmission("EXCHANGE_TOO_MANY_ITEMS");   // G4b: single item
        boolean requirePhotos = Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT portal_require_photos FROM tenants WHERE id = ?", Boolean.class, tenantId));
        Set<UUID> allPhotos = new HashSet<>();
        for (SubmitLine line : req.lines()) {
            if (line == null) throw new InvalidSubmission("ITEMS_INVALID");
            List<UUID> ids = line.photos();
            if (ids.size() > ReturnPhotos.MAX_PER_LINE || (requirePhotos && ids.isEmpty())) throw new InvalidSubmission("PHOTOS_INVALID");
            for (UUID id : ids) if (id == null || !allPhotos.add(id)) throw new InvalidSubmission("PHOTOS_INVALID");
        }

        // The request's items now (variant, untracked line, reason, replacement), in order.
        List<Map<String, Object>> existing = jdbc.queryForList(
            "SELECT i.id, i.variant_id, i.order_item_id, i.reason_code, i.replacement_variant_id FROM return_request_items i " +
            "WHERE i.request_id = ? AND i.tenant_id = ? AND i.active ORDER BY i.created_at, i.id", requestId, tenantId);
        if (existing.size() + req.lines().size() > com.traceability.integrations.bosta.BostaV2Client.EXCHANGE_MAX_ITEMS) {
            throw new InvalidSubmission("EXCHANGE_TOO_MANY_ITEMS");
        }
        List<UUID> newReplacements = validExchanges(tenantId, orderId, req);
        boolean replacementKind = ReplacementRule.KIND_REPLACEMENT.equals(rq.get("exchange_kind"));
        if (asksForSameItem(tenantId, orderId, req) != replacementKind) throw new InvalidSubmission("EXCHANGE_MIXED_KINDS");
        List<UUID> allReplacements = new ArrayList<>();
        for (Map<String, Object> e : existing) allReplacements.add((UUID) e.get("replacement_variant_id"));
        allReplacements.addAll(newReplacements);
        if (!ReturnRequestService.replacementsInStock(jdbc, allReplacements, tenantId, requestId)) throw new InvalidSubmission("REPLACEMENT_OUT_OF_STOCK");

        List<Object[]> items = bindItems(tenantId, orderId, req.lines());
        Map<SubmitLine, UUID> replacementOf = new IdentityHashMap<>();
        for (int i = 0; i < req.lines().size(); i++) replacementOf.put(req.lines().get(i), newReplacements.get(i));

        // Priced for EVERY item now on the request (the same calculator, the request's own pickup area).
        Priced priced = null;
        List<UUID> lineReplacements = new ArrayList<>();
        if (prices != null) {
            List<PortalAmounts.Item> feeItems = new ArrayList<>();
            List<Swap> swaps = new ArrayList<>();
            int k = 0;
            for (Map<String, Object> e : existing) {
                feeItems.add(prices.item(String.valueOf(k++), (UUID) e.get("variant_id"), (UUID) e.get("order_item_id"),
                    (String) e.get("reason_code")));
                swaps.add(swapOf(tenantId, (UUID) e.get("variant_id"), (UUID) e.get("replacement_variant_id")));
                lineReplacements.add((UUID) e.get("replacement_variant_id"));
            }
            for (Object[] it : items) {
                feeItems.add(prices.item(String.valueOf(k++), (UUID) it[1], (UUID) it[3], (String) it[2]));
                swaps.add(swapOf(tenantId, (UUID) it[1], replacementOf.get((SubmitLine) it[5])));
                lineReplacements.add(replacementOf.get((SubmitLine) it[5]));
            }
            if (swaps.contains(null)) throw new InvalidSubmission("REPLACEMENT_MISSING");
            String[] area = rq.get("pickup_city_id") != null
                ? new String[]{(String) rq.get("pickup_city_id"), (String) rq.get("pickup_district_id")}
                : pickupAreas.storedDeliveryArea(tenantId, orderId);
            priced = price(tenantId, "exchange", feeItems, area, swaps);
            if (priced != null && priced.block() != null) throw new InvalidSubmission("EXCHANGE_PRICE_BLOCKED");
        }

        List<String> itemIds = new ArrayList<>();
        for (Map<String, Object> e : existing) itemIds.add(e.get("id").toString());
        Map<SubmitLine, UUID> firstItem = new IdentityHashMap<>();
        for (Object[] it : items) {
            UUID itemId = jdbc.queryForObject(
                "INSERT INTO return_request_items (tenant_id, request_id, piece_id, variant_id, reason_code, " +
                "    replacement_variant_id, order_item_id, unit_no) VALUES (?, ?, ?, ?, ?, ?, ?, ?) RETURNING id",
                UUID.class, tenantId, requestId, it[0], it[1], it[2], replacementOf.get((SubmitLine) it[5]), it[3], it[4]);
            firstItem.putIfAbsent((SubmitLine) it[5], itemId);
            itemIds.add(itemId.toString());
        }
        if (priced != null) {
            PortalAmounts.refreeze(jdbc, tenantId, requestId, priced.quote().rekey(itemIds), lineReplacements, priced.lineDiffs());
        }
        ReturnPhotos photos = new ReturnPhotos(jdbc);
        for (SubmitLine line : req.lines()) {
            List<UUID> ids = line.photos();
            if (ids.isEmpty()) continue;
            UUID itemId = firstItem.get(line);
            if (itemId == null || photos.claim(tenantId, orderId, requestId, itemId, ids) != ids.size()) throw new InvalidSubmission("PHOTOS_INVALID");
        }
        requests.event(tenantId, requestId, "item_added", null, ReturnRequestLifecycle.meta(
            "items", items.size(), "total_items", itemIds.size(),
            "replacement_variant_ids", newReplacements.stream().map(UUID::toString).toList()));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("reference", reference);
        body.put("status", "requested");
        body.put("itemsCount", itemIds.size());
        // R4d: a held exchange's Shopify return no longer matches its lines — it is undone and a fresh return with
        // every line is held again (after this transaction commits).
        if (ShopifyExchangeHoldService.holdAgain(jdbc, tenantId, requestId, "add_item") && shopifyReturnSync != null) {
            shopifyReturnSync.nudge(tenantId, requestId);
        }
        return body;
    }

    /** Step 6a — the variant of an untracked, returnable line of this order; null otherwise. */
    private UUID untrackedLineVariant(UUID tenantId, UUID orderId, UUID orderItemId) {
        return jdbc.queryForList(
            "SELECT oi.variant_id FROM order_items oi JOIN variants v ON v.id = oi.variant_id " +
            "WHERE oi.id = ? AND oi.tenant_id = ? AND oi.order_id = ? AND v.non_returnable = false AND " + LINE_UNTRACKED_SQL,
            UUID.class, orderItemId, tenantId, orderId).stream().findFirst().orElse(null);
    }

    /**
     * Step 6a — binds {@code line.quantity()} units of an untracked order line: the first free
     * unit numbers in 1..cap (cap as in lookup). A unit is taken when an item of it isn't
     * released (not_coming), or when this submission already bound it. A concurrent submission
     * choosing the same unit collides on return_request_items_one_active_per_unit → 409.
     */
    private void bindUntrackedUnits(UUID tenantId, UUID orderId, SubmitLine line,
                                    Map<UUID, Set<Integer>> boundUnits, List<Object[]> items) {
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT oi.variant_id, " + UNTRACKED_CAP_SQL + " AS cap " +
            "FROM order_items oi JOIN variants v ON v.id = oi.variant_id " +
            "WHERE oi.id = ? AND oi.tenant_id = ? AND oi.order_id = ? AND v.non_returnable = false AND " + LINE_UNTRACKED_SQL,
            line.orderItemId(), tenantId, orderId);
        if (rows.isEmpty()) throw new InvalidSubmission("ITEM_NOT_AVAILABLE");
        UUID variantId = (UUID) rows.get(0).get("variant_id");
        if (line.variantId() != null && !line.variantId().equals(variantId)) throw new InvalidSubmission("ITEMS_INVALID");
        int cap = ((Number) rows.get(0).get("cap")).intValue();
        Set<Integer> taken = new HashSet<>(jdbc.queryForList(
            "SELECT unit_no::int FROM return_request_items WHERE order_item_id = ? AND tenant_id = ? " +
            "  AND item_status <> 'not_coming'", Integer.class, line.orderItemId(), tenantId));
        Set<Integer> mine = boundUnits.computeIfAbsent(line.orderItemId(), k -> new HashSet<>());
        List<Integer> free = new ArrayList<>();
        for (int unit = 1; unit <= cap && free.size() < line.quantity(); unit++) {
            if (!taken.contains(unit) && !mine.contains(unit)) free.add(unit);
        }
        if (free.size() < line.quantity()) throw new InvalidSubmission("ITEM_NOT_AVAILABLE");
        for (Integer unit : free) {
            mine.add(unit);
            items.add(new Object[]{null, variantId, line.reasonCode(), line.orderItemId(), unit, line});
        }
    }

    /** RR- + 6 characters from an unambiguous alphabet, unused within this tenant (ReturnReferences). */
    private String newReference(UUID tenantId) {
        return ReturnReferences.newReference(jdbc, tenantId);
    }

    private void recordAttempt(UUID tenantId, String orderKey, boolean success, String ipHash, String ondemandOutcome) {
        jdbc.update(
            "INSERT INTO portal_lookup_attempts (tenant_id, order_key, success, ip_hash, ondemand_outcome) VALUES (?, ?, ?, ?, ?)",
            tenantId, orderKey, success, ipHash, ondemandOutcome);
    }

    /**
     * P4c: an on-demand answer that says nothing about what the customer typed — the portal's Bosta
     * budget was full (busy) or the store can't look up old orders (unavailable) — never counts toward
     * the per-order / per-IP failure throttles.
     */
    private static final String NOT_THE_CUSTOMERS_FAULT =
        "  AND (ondemand_outcome IS NULL OR ondemand_outcome NOT IN ('busy', 'unavailable')) ";

    // ── P1: the uploaded logo, public ───────────────────────────────────────────

    /** {@code current}: the request's ?v= is this logo's version — the URL can be cached for good. */
    public record PublicLogo(String contentType, String etag, byte[] bytes, boolean current) {}

    /**
     * GET /api/v1/portal/{slug}/logo — the slug's tenant's uploaded logo (hatch #14 → runAs + RLS;
     * the asset is read through the tenant row, so only that tenant's current logo can come back).
     * Empty for an unknown/disabled slug or no uploaded logo. When {@code ifNoneMatch} equals the
     * ETag, bytes is null (304) and the bytes are never read.
     */
    public Optional<PublicLogo> logo(String slug, String ifNoneMatch, String version) {
        UUID tenantId = resolveTenant(slug);
        if (tenantId == null) return Optional.empty();
        return Optional.ofNullable(TenantContext.runAs(tenantId, () -> tx.execute(s -> {
            List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT a.id, a.content_type, a.sha256 FROM tenants t " +
                "JOIN portal_assets a ON a.id = t.portal_logo_asset_id AND a.tenant_id = t.id " +
                "WHERE t.id = ?", tenantId);
            if (rows.isEmpty()) return null;
            String sha = (String) rows.get(0).get("sha256");
            String etag = "\"" + sha + "\"";
            boolean current = PortalLogoService.version(sha).equals(version);
            String contentType = (String) rows.get(0).get("content_type");
            if (etag.equals(ifNoneMatch)) return new PublicLogo(contentType, etag, null, current);
            byte[] bytes = jdbc.queryForObject(
                "SELECT bytes FROM portal_assets WHERE id = ? AND tenant_id = ?",
                byte[].class, rows.get(0).get("id"), tenantId);
            return new PublicLogo(contentType, etag, bytes, current);
        })));
    }

    private RefundDetailsCipher refundCipher;
    private final com.fasterxml.jackson.databind.ObjectMapper refundMapper = new com.fasterxml.jackson.databind.ObjectMapper();

    /** P2: encrypts the customer's refund details (absent in tests that never enable refund methods). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setRefundDetailsCipher(RefundDetailsCipher refundCipher) {
        this.refundCipher = refundCipher;
    }

    /** Lazy v0 for the delivery-city lookup (2026-10-04) — forwarded to this service's PickupAreaService. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setRawRefresher(com.traceability.integrations.bosta.ShipmentRawRefresher rawRefresher) {
        pickupAreas.setRawRefresher(rawRefresher);
    }
}
