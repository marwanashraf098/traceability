package com.traceability.billing.checkout;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.traceability.billing.BillingPeriods;
import com.traceability.billing.kashier.CustomerReferences;
import com.traceability.billing.kashier.KashierAmount;
import com.traceability.billing.kashier.KashierClient;
import com.traceability.billing.kashier.KashierException;
import com.traceability.billing.kashier.KashierProvider;
import com.traceability.billing.kashier.MerchantOrderIds;
import com.traceability.billing.recovery.BillingDowngrade;
import com.traceability.billing.recovery.BillingRecoverySettings;
import com.traceability.billing.renewal.BillingRenewalService;
import com.traceability.tenancy.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Kashier S4 — the owner's Billing page and the first-payment checkout. Every method runs on the request thread under
 * the caller's tenant (TenantContextFilter); none is @Transactional — each opens its own short transactions so that
 * NO transaction is open while Kashier is called.
 *
 * <p><b>Checkout</b> (Free / trial → a first paid plan; upgrades are a later slice):
 * <ol>
 *   <li>Transaction 1 (tenant advisory lock): the subscription must be none / free / trialing; the price is read
 *       from {@code billing_plans} (latest active version) — never from the client; an open checkout for the SAME
 *       plan whose session is still good is reused (double click, second tab); any other in-flight first attempt
 *       refuses (the per-tenant partial unique backs this up). Then the Kashier customer row (once) and the attempt
 *       ('pending', its own {@link MerchantOrderIds} reference) + ledger {@code checkout_started}.</li>
 *   <li>No transaction: Kashier creates the hosted session (save card forced, MONTHLY RECURRING agreement, 3DS on,
 *       webhook + redirect URLs from configuration, 30 minutes).</li>
 *   <li>Transaction 2: the session id / URL / expiry are stored on the attempt. Kashier refused or didn't answer →
 *       the attempt is 'failed' (no one has a link to that reference, so it can never be paid) and the owner may
 *       try again.</li>
 * </ol>
 * Nothing here activates anything: only {@link BillingActivationService} does, after Kashier confirms server-side.
 */
@Service
public class BillingCheckoutService {

    private static final Logger log = LoggerFactory.getLogger(BillingCheckoutService.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> PAID_PLANS = Set.of("plus", "pro", "max");
    private static final Set<String> INTERVALS = Set.of("month", "year");
    /** A reused session must still have this long to run. */
    private static final Duration REUSE_MARGIN = Duration.ofMinutes(2);

    public record CheckoutResult(UUID attemptId, String redirectUrl, boolean reused) {}

    record Plan(String code, String interval, int version, long amountMinor) {}

    record InFlight(UUID id, String status, String planCode, String interval, String sessionUrl,
                    OffsetDateTime sessionExpiresAt) {}

    private final KashierProvider provider;
    private final BillingKashier kashier;
    private final BillingActivationService activation;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Duration sessionLength;
    private final BillingRecoverySettings recovery;

    /** Kashier S6b — GET /billing's {@code usage}. Optional: a hand-built service (tests) has none → not sent. */
    private com.traceability.billing.entitlements.PlanLimitNotices planLimits;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPlanLimits(com.traceability.billing.entitlements.PlanLimitNotices planLimits) {
        this.planLimits = planLimits;
    }

    public BillingCheckoutService(KashierProvider provider, BillingKashier kashier, BillingActivationService activation,
                                  JdbcTemplate jdbc, PlatformTransactionManager txm, BillingRecoverySettings recovery,
                                  @Value("${traced.billing.checkout.session-minutes:30}") long sessionMinutes) {
        this.provider = provider;
        this.kashier = kashier;
        this.activation = activation;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txm);
        this.sessionLength = Duration.ofMinutes(sessionMinutes);
        this.recovery = recovery;
    }

    // ── checkout ────────────────────────────────────────────────────────────────

    public CheckoutResult checkout(UUID userId, String planCode, String interval) {
        UUID tenantId = TenantContext.require();
        String code = planCode == null ? "" : planCode.trim().toLowerCase(Locale.ROOT);
        String iv = interval == null ? "" : interval.trim().toLowerCase(Locale.ROOT);
        if (!PAID_PLANS.contains(code) || !INTERVALS.contains(iv)) throw new BillingException(BillingException.Code.INVALID_PLAN);
        String mode = provider.config().mode().name().toLowerCase(Locale.ROOT);

        // An open attempt whose session already ran out is settled first (Kashier read, no transaction open), so the
        // owner can start again right away instead of waiting for the sweeper.
        InFlight stale = tx.execute(s -> inFlight(tenantId));
        if (stale != null && "pending".equals(stale.status()) && stale.sessionExpiresAt() != null
                && stale.sessionExpiresAt().toInstant().isBefore(Instant.now())) {
            try {
                activation.settle(tenantId, stale.id(), "checkout");
            } catch (KashierException e) {
                log.info("billing checkout: settling the expired attempt failed ({}) — refusing", e.getMessage());
            }
        }

        Object first = tx.execute(s -> {
            jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", tenantId + ":billing-checkout");
            String state = jdbc.queryForList("SELECT state FROM billing_subscriptions WHERE tenant_id = ?", String.class,
                    tenantId).stream().findFirst().orElse(null);
            if ("active".equals(state) || "past_due".equals(state)) {
                throw new BillingException(BillingException.Code.ALREADY_SUBSCRIBED);
            }
            InFlight open = inFlight(tenantId);
            if (open != null) {
                if (!"pending".equals(open.status())) throw new BillingException(BillingException.Code.CHECKOUT_UNDER_REVIEW);
                boolean usable = open.sessionUrl() != null
                        && open.sessionExpiresAt().toInstant().isAfter(Instant.now().plus(REUSE_MARGIN));
                if (usable && code.equals(open.planCode()) && iv.equals(open.interval())) {
                    return new CheckoutResult(open.id(), open.sessionUrl(), true);
                }
                throw new BillingException(BillingException.Code.CHECKOUT_IN_PROGRESS);
            }
            Plan plan = plan(code, iv);
            if (plan == null) throw new BillingException(BillingException.Code.INVALID_PLAN);

            jdbc.update("INSERT INTO billing_customers (tenant_id, mode, customer_reference) VALUES (?, ?, ?) "
                    + "ON CONFLICT (tenant_id, mode) DO NOTHING", tenantId, mode, CustomerReferences.forTenant(tenantId));
            UUID attemptId = UUID.randomUUID();
            String ref = MerchantOrderIds.generate(tenantId, attemptId);
            jdbc.update("""
                    INSERT INTO billing_charge_attempts
                        (id, tenant_id, kind, merchant_order_id, amount_minor, currency, mode, status, send_started_at,
                         plan_code, interval, plan_version, created_by)
                    VALUES (?, ?, 'first', ?, ?, 'EGP', ?, 'pending', now(), ?, ?, ?, ?)
                    """, attemptId, tenantId, ref, plan.amountMinor(), mode, plan.code(), plan.interval(),
                    plan.version(), userId);
            ObjectNode d = JSON.createObjectNode();
            d.put("attempt_id", attemptId.toString());
            d.put("merchant_order_id", ref);
            d.put("plan_code", plan.code());
            d.put("interval", plan.interval());
            d.put("plan_version", plan.version());
            d.put("amount_minor", plan.amountMinor());
            d.put("mode", mode);
            jdbc.update("INSERT INTO billing_events (tenant_id, type, actor_type, actor_id, details) "
                    + "VALUES (?, 'checkout_started', 'user', ?, ?::jsonb)", tenantId, userId, d.toString());
            return new Object[]{attemptId, ref, plan};
        });
        if (first instanceof CheckoutResult reused) return reused;

        Object[] created = (Object[]) first;
        UUID attemptId = (UUID) created[0];
        String ref = (String) created[1];
        Plan plan = (Plan) created[2];
        String customerRef = tx.execute(s -> jdbc.queryForObject(
                "SELECT customer_reference FROM billing_customers WHERE tenant_id = ? AND mode = ?", String.class,
                tenantId, mode));

        KashierClient.Session session;
        Instant expireAt = Instant.now().plus(sessionLength);
        try {
            session = kashier.createSession(new KashierClient.SessionRequest(   // no transaction open here
                    KashierAmount.ofMinor(plan.amountMinor(), provider.config().maxAmountMinor()), ref, customerRef,
                    null, expireAt, description(plan)));
        } catch (KashierException | IllegalArgumentException e) {
            tx.executeWithoutResult(s -> markSessionFailed(tenantId, attemptId, userId, e));
            log.warn("billing checkout: Kashier session not created tenant={} attempt={} ({})", tenantId, attemptId,
                    e instanceof KashierException ke ? ke.getMessage() : "invalid request");
            throw new BillingException(BillingException.Code.PAYMENT_PAGE_UNAVAILABLE);
        }
        String url = session.sessionUrl().toString();
        tx.executeWithoutResult(s -> jdbc.update("""
                UPDATE billing_charge_attempts
                   SET kashier_session_id = ?, session_url = ?, session_expires_at = ?
                 WHERE id = ? AND status = 'pending' AND kashier_session_id IS NULL
                """, session.sessionId(), url, OffsetDateTime.ofInstant(expireAt, java.time.ZoneOffset.UTC), attemptId));
        log.info("billing checkout started tenant={} attempt={} plan={}/{} mode={}", tenantId, attemptId, plan.code(),
                plan.interval(), mode);
        return new CheckoutResult(attemptId, url, false);
    }

    private void markSessionFailed(UUID tenantId, UUID attemptId, UUID userId, RuntimeException cause) {
        int n = jdbc.update("""
                UPDATE billing_charge_attempts
                   SET status = 'failed', response_code = 'session_not_created', settled_at = now(), settled_by = 'system'
                 WHERE id = ? AND status = 'pending'
                """, attemptId);
        if (n == 1) {
            ObjectNode d = JSON.createObjectNode();
            d.put("attempt_id", attemptId.toString());
            d.put("code", "session_not_created");
            putKashierRefusal(d, cause);
            jdbc.update("INSERT INTO billing_events (tenant_id, type, actor_type, details) "
                    + "VALUES (?, 'first_payment_failed', 'system', ?::jsonb)", tenantId, d.toString());
        }
    }

    /**
     * 2026-12-05: why Kashier didn't create the session, on the ledger row — its HTTP status (0 = no answer) and its
     * safe code (KashierClient already reduced it to a token), or "invalid_request" when we refused to send.
     * Never a body, key or token.
     */
    public static void putKashierRefusal(ObjectNode d, RuntimeException cause) {
        if (cause instanceof KashierException ke) {
            d.put("http_status", ke.httpStatus());
            d.put("kashier_outcome", ke.kind().name().toLowerCase(Locale.ROOT));
            if (ke.kashierCode() != null) d.put("kashier_code", ke.kashierCode());
        } else {
            d.put("kashier_outcome", "invalid_request");
        }
    }

    private static String description(Plan p) {
        String name = Character.toUpperCase(p.code().charAt(0)) + p.code().substring(1);
        return "Traced " + name + " — " + ("year".equals(p.interval()) ? "yearly" : "monthly");
    }

    // ── S6a: "Use another card" ───────────────────────────────────────────────

    /**
     * S6a — "Use another card" for a {@code past_due} subscription: a hosted Kashier session (save card forced, like
     * the first payment) for the DECLINED period's own amount. Same three steps as {@link #checkout}: tx 1 (tenant
     * advisory lock) — the subscription must be past_due in the running mode with a declined period; an open session
     * for that period is reused; any other in-flight attempt on it refuses; a 'recovery' attempt is created. No
     * transaction: Kashier creates the session. tx 2: the session is stored (Kashier refused → the attempt 'failed').
     * Nothing here pays or changes the subscription: {@link BillingActivationService} settles it after Kashier confirms,
     * and the new card replaces the old one (whose token is then deleted at Kashier).
     */
    public CheckoutResult recoverySession(UUID userId) {
        UUID tenantId = TenantContext.require();
        String mode = provider.config().mode().name().toLowerCase(Locale.ROOT);

        InFlight stale = tx.execute(s -> openRecovery(tenantId));
        if (stale != null && "pending".equals(stale.status()) && stale.sessionExpiresAt() != null
                && stale.sessionExpiresAt().toInstant().isBefore(Instant.now())) {
            try {
                activation.settle(tenantId, stale.id(), "recovery");
            } catch (KashierException e) {
                log.info("billing recovery: settling the expired attempt failed ({}) — refusing", e.getMessage());
            }
        }

        Object first = tx.execute(s -> {
            jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", tenantId + ":billing-checkout");
            List<Map<String, Object>> subs = jdbc.queryForList("""
                    SELECT id, state, mode, current_period_end FROM billing_subscriptions WHERE tenant_id = ? FOR UPDATE
                    """, tenantId);
            if (subs.isEmpty() || !"past_due".equals(subs.get(0).get("state"))) {
                throw new BillingException(BillingException.Code.NOT_PAST_DUE);
            }
            Map<String, Object> sub = subs.get(0);
            if (!mode.equals(sub.get("mode"))) throw new BillingException(BillingException.Code.PAY_NOW_UNAVAILABLE);
            Map<String, Object> period = BillingRenewalService.declinedPeriod(jdbc, tenantId, (UUID) sub.get("id"),
                    toOdt(sub.get("current_period_end")));
            if (period == null) throw new BillingException(BillingException.Code.PAY_NOW_UNAVAILABLE);
            UUID periodId = (UUID) period.get("id");
            List<Map<String, Object>> open = jdbc.queryForList("""
                    SELECT id, status, kind, session_url, session_expires_at FROM billing_charge_attempts
                     WHERE period_id = ? AND status IN ('pending', 'failed_ambiguous', 'needs_review')
                    """, periodId);
            if (!open.isEmpty()) {
                Map<String, Object> o = open.get(0);
                OffsetDateTime exp = o.get("session_expires_at") == null ? null : toOdt(o.get("session_expires_at"));
                boolean usable = "recovery".equals(o.get("kind")) && "pending".equals(o.get("status"))
                        && o.get("session_url") != null && exp != null
                        && exp.toInstant().isAfter(Instant.now().plus(REUSE_MARGIN));
                if (usable) return new CheckoutResult((UUID) o.get("id"), (String) o.get("session_url"), true);
                throw new BillingException(BillingException.Code.PAYMENT_IN_PROGRESS);
            }
            jdbc.update("INSERT INTO billing_customers (tenant_id, mode, customer_reference) VALUES (?, ?, ?) "
                    + "ON CONFLICT (tenant_id, mode) DO NOTHING", tenantId, mode, CustomerReferences.forTenant(tenantId));
            UUID attemptId = UUID.randomUUID();
            String ref = MerchantOrderIds.generate(tenantId, attemptId);
            long amount = ((Number) period.get("amount_minor")).longValue();
            Plan plan = new Plan((String) period.get("plan_code"), (String) period.get("interval"),
                    ((Number) period.get("plan_version")).intValue(), amount);
            try {
                jdbc.update("""
                        INSERT INTO billing_charge_attempts
                            (id, tenant_id, period_id, kind, merchant_order_id, amount_minor, currency, mode, status,
                             send_started_at, plan_code, interval, plan_version, created_by)
                        VALUES (?, ?, ?, 'recovery', ?, ?, 'EGP', ?, 'pending', now(), ?, ?, ?, ?)
                        """, attemptId, tenantId, periodId, ref, amount, mode, plan.code(), plan.interval(),
                        plan.version(), userId);
            } catch (org.springframework.dao.DuplicateKeyException e) {
                throw new BillingException(BillingException.Code.PAYMENT_IN_PROGRESS);
            }
            ObjectNode d = JSON.createObjectNode();
            d.put("attempt_id", attemptId.toString());
            d.put("merchant_order_id", ref);
            d.put("period_id", periodId.toString());
            d.put("plan_code", plan.code());
            d.put("interval", plan.interval());
            d.put("plan_version", plan.version());
            d.put("amount_minor", amount);
            d.put("mode", mode);
            jdbc.update("INSERT INTO billing_events (tenant_id, subscription_id, type, actor_type, actor_id, details) "
                    + "VALUES (?, ?, 'recovery_checkout_started', 'user', ?, ?::jsonb)", tenantId, sub.get("id"), userId,
                    d.toString());
            return new Object[]{attemptId, ref, plan};
        });
        if (first instanceof CheckoutResult reused) return reused;

        Object[] created = (Object[]) first;
        UUID attemptId = (UUID) created[0];
        String ref = (String) created[1];
        Plan plan = (Plan) created[2];
        String customerRef = tx.execute(s -> jdbc.queryForObject(
                "SELECT customer_reference FROM billing_customers WHERE tenant_id = ? AND mode = ?", String.class,
                tenantId, mode));
        KashierClient.Session session;
        Instant expireAt = Instant.now().plus(sessionLength);
        try {
            session = kashier.createSession(new KashierClient.SessionRequest(   // no transaction open here
                    KashierAmount.ofMinor(plan.amountMinor(), provider.config().maxAmountMinor()), ref, customerRef,
                    null, expireAt, description(plan) + " renewal"));
        } catch (KashierException | IllegalArgumentException e) {
            tx.executeWithoutResult(s -> {
                int n = jdbc.update("""
                        UPDATE billing_charge_attempts
                           SET status = 'failed', response_code = 'session_not_created', settled_at = now(),
                               settled_by = 'system'
                         WHERE id = ? AND status = 'pending'
                        """, attemptId);
                if (n == 1) {
                    ObjectNode d = JSON.createObjectNode();
                    d.put("attempt_id", attemptId.toString());
                    d.put("code", "session_not_created");
                    putKashierRefusal(d, e);
                    jdbc.update("INSERT INTO billing_events (tenant_id, type, actor_type, details) "
                            + "VALUES (?, 'recovery_payment_failed', 'system', ?::jsonb)", tenantId, d.toString());
                }
            });
            log.warn("billing recovery: Kashier session not created tenant={} attempt={} ({})", tenantId, attemptId,
                    e instanceof KashierException ke ? ke.getMessage() : "invalid request");
            throw new BillingException(BillingException.Code.PAYMENT_PAGE_UNAVAILABLE);
        }
        String url = session.sessionUrl().toString();
        tx.executeWithoutResult(s -> jdbc.update("""
                UPDATE billing_charge_attempts
                   SET kashier_session_id = ?, session_url = ?, session_expires_at = ?
                 WHERE id = ? AND status = 'pending' AND kashier_session_id IS NULL
                """, session.sessionId(), url, OffsetDateTime.ofInstant(expireAt, java.time.ZoneOffset.UTC), attemptId));
        log.info("billing recovery session started tenant={} attempt={} mode={}", tenantId, attemptId, mode);
        return new CheckoutResult(attemptId, url, false);
    }

    private InFlight openRecovery(UUID tenantId) {
        List<InFlight> rows = jdbc.query("""
                SELECT id, status, plan_code, interval, session_url, session_expires_at
                  FROM billing_charge_attempts
                 WHERE tenant_id = ? AND kind = 'recovery' AND status = 'pending'
                 ORDER BY created_at DESC LIMIT 1
                """, (rs, i) -> new InFlight(rs.getObject("id", UUID.class), rs.getString("status"),
                rs.getString("plan_code"), rs.getString("interval"), rs.getString("session_url"),
                rs.getObject("session_expires_at", OffsetDateTime.class)), tenantId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * S6a — the Billing page's past_due block (in the caller's transaction): since when, the exact downgrade time
     * (BillingDowngrade), the amount owed, the saved card, and what the owner can do now. Null when not past_due.
     */
    private Map<String, Object> pastDue(UUID tenantId) {
        List<Map<String, Object>> subs = jdbc.queryForList("""
                SELECT id, mode, current_period_end, past_due_since FROM billing_subscriptions
                 WHERE tenant_id = ? AND state = 'past_due'
                """, tenantId);
        if (subs.isEmpty()) return null;
        Map<String, Object> sub = subs.get(0);
        Instant since = toOdt(sub.get("past_due_since")).toInstant();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("since", since.toString());
        out.put("downgradeAt", BillingDowngrade.downgradeAt(since, recovery.downgradeMinGrace()).toString());
        Map<String, Object> period = sub.get("current_period_end") == null ? null
                : BillingRenewalService.declinedPeriod(jdbc, tenantId, (UUID) sub.get("id"), toOdt(sub.get("current_period_end")));
        out.put("reason", period == null ? "other" : "declined");
        if (period != null) out.put("amountMinor", period.get("amount_minor"));
        // The saved card — what "Pay now with saved card" would charge; not offered while KASHIER_SAVE_CARD_ENABLED
        // is false (Phase A fallback: no card is saved, the saved-card button is hidden).
        if (saveCardEnabled()) jdbc.queryForList("SELECT brand, last4 FROM billing_payment_methods WHERE tenant_id = ? "
                + "AND mode = ? AND status = 'active'", tenantId, sub.get("mode")).stream().findFirst().ifPresent(c -> {
                    Map<String, Object> card = new LinkedHashMap<>();
                    if (c.get("brand") != null) card.put("brand", c.get("brand"));
                    if (c.get("last4") != null) card.put("last4", c.get("last4"));
                    out.put("card", card);
                });
        boolean can = recovery.payNowEnabled() && period != null;
        out.put("canPay", can);
        if (period != null) {
            Map<String, Object> counts = jdbc.queryForMap("""
                    SELECT count(*) FILTER (WHERE status IN ('pending', 'failed_ambiguous', 'needs_review')) AS in_flight,
                           count(*) FILTER (WHERE kind = 'renewal' AND created_by IS NOT NULL AND created_at >= ?) AS tries
                      FROM billing_charge_attempts WHERE period_id = ?
                    """, Instant.now().atZone(BillingPeriods.CAIRO).toLocalDate()
                            .atStartOfDay(BillingPeriods.CAIRO).toOffsetDateTime(), period.get("id"));
            out.put("processing", ((Number) counts.get("in_flight")).longValue() > 0);
            out.put("savedCardTriesLeft", Math.max(0, recovery.payNowDailyCap() - ((Number) counts.get("tries")).intValue()));
        }
        return out;
    }

    private static OffsetDateTime toOdt(Object v) {
        if (v instanceof OffsetDateTime o) return o;
        if (v instanceof java.sql.Timestamp t) return t.toInstant().atOffset(java.time.ZoneOffset.UTC);
        throw new IllegalStateException("unexpected timestamp type");
    }

    // ── reads ───────────────────────────────────────────────────────────────────

    /** Kashier S8 — the Billing page's trial keys. Optional (a hand-built service has none). */
    private com.traceability.billing.trial.BillingTrials billingTrials;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setBillingTrials(com.traceability.billing.trial.BillingTrials billingTrials) {
        this.billingTrials = billingTrials;
    }

    /** Change card — GET /billing's {@code card} / {@code cardUpdate}. Optional (a hand-built service has none). */
    private BillingCardUpdateService cardUpdate;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setCardUpdate(BillingCardUpdateService cardUpdate) {
        this.cardUpdate = cardUpdate;
    }

    /** The Billing page: current plan, the plans on sale, an open checkout. */
    public Map<String, Object> overview() {
        UUID tenantId = TenantContext.require();
        return tx.execute(s -> {
            Map<String, Object> out = new LinkedHashMap<>();
            Map<String, Object> sub = new LinkedHashMap<>();
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    SELECT s.state, s.plan_code, s.interval, s.current_period_end, s.trial_ends_at,
                           CASE WHEN s.state IN ('active', 'past_due') THEN p.amount_minor END AS amount_minor
                      FROM billing_subscriptions s
                      LEFT JOIN billing_plans p
                        ON p.code = s.plan_code AND p.interval = s.interval AND p.version = s.plan_version
                     WHERE s.tenant_id = ?
                    """, tenantId);
            if (rows.isEmpty()) {
                sub.put("state", "free");
                sub.put("planCode", "free");
            } else {
                Map<String, Object> r = rows.get(0);
                sub.put("state", r.get("state"));
                sub.put("planCode", r.get("plan_code"));
                sub.put("interval", r.get("interval"));
                if (r.get("current_period_end") != null) sub.put("currentPeriodEnd", r.get("current_period_end").toString());
                if (r.get("trial_ends_at") != null) sub.put("trialEndsAt", r.get("trial_ends_at").toString());
                // Restyle 2026-12-07: the subscription's OWN price (its plan_version — what the renewal charges),
                // shown on the current-plan card; only for a paid subscription.
                if (r.get("amount_minor") != null) sub.put("amountMinor", ((Number) r.get("amount_minor")).longValue());
            }
            out.put("subscription", sub);
            // Kashier S8 — trial / no-trial / before-paid-start keys (absent while the trial switch is off).
            if (billingTrials != null && billingTrials.settings().enabled()) out.putAll(billingTrials.overview(tenantId));
            // S6b: the catalog's limits / features are read through Entitlements (the one reader of those columns).
            out.put("plans", com.traceability.billing.entitlements.Entitlements.catalog(jdbc).stream()
                    .map(BillingCheckoutService::planView).toList());
            InFlight open = inFlight(tenantId);
            if (open != null) {
                Map<String, Object> c = new LinkedHashMap<>();
                c.put("attemptId", open.id().toString());
                c.put("status", publicStatus(open.status()));
                c.put("planCode", open.planCode());
                c.put("interval", open.interval());
                out.put("checkout", c);
            }
            Map<String, Object> pastDue = pastDue(tenantId);
            if (pastDue != null) out.put("pastDue", pastDue);
            // S6b — usage against the effective plan's limits (the usage bars).
            if (planLimits != null) out.put("usage", planLimits.usage(tenantId));
            // The saved card (brand, last 4, expiry) — always for an active / past_due subscription (billing restyle
            // review, 2026-12-07); with the Change card switch on, also for any state (the dashed "no card" note).
            // `cardUpdate` (the Change card button) only while TRACED_BILLING_CARD_UPDATE_ENABLED is on.
            // No-save-card fallback (Phase A, 2026-12-10): tells the screen to hide Change card, the saved-card Pay now
            // and immediate upgrades — "save_card_off" while KASHIER_SAVE_CARD_ENABLED is false, "no_card" for a paid
            // subscription with no active card in the running mode. Absent otherwise.
            String noSavedCard = noSavedCardReason(tenantId, (String) sub.get("state"));
            if (noSavedCard != null) out.put("noSavedCard", noSavedCard);
            if (cardUpdate != null) {
                boolean enabled = cardUpdate.settings().enabled() && saveCardEnabled();
                Object state = sub.get("state");
                if (enabled || "active".equals(state) || "past_due".equals(state)) {
                    Map<String, Object> card = cardUpdate.card(tenantId);
                    if (card != null) out.put("card", card);
                }
                if (enabled) out.put("cardUpdate", cardUpdate.cardUpdate(tenantId));
            }
            return out;
        });
    }

    /** KASHIER_SAVE_CARD_ENABLED — true when Kashier isn't configured (nothing to hide then). */
    private boolean saveCardEnabled() {
        return !provider.available() || provider.config().saveCardEnabled();
    }

    private String noSavedCardReason(UUID tenantId, String state) {
        if (!provider.available()) return null;
        if (!provider.config().saveCardEnabled()) return "save_card_off";
        if (!"active".equals(state) && !"past_due".equals(state)) return null;
        String mode = provider.config().mode().name().toLowerCase(Locale.ROOT);
        boolean card = !jdbc.queryForList("SELECT 1 FROM billing_payment_methods WHERE tenant_id = ? AND mode = ? "
                + "AND status = 'active' LIMIT 1", tenantId, mode).isEmpty();
        return card ? null : "no_card";
    }

    /** The return page's poll: the tenant's newest first-payment attempt. */
    public Map<String, Object> current() {
        UUID tenantId = TenantContext.require();
        return tx.execute(s -> {
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    SELECT id, status, plan_code, interval, amount_minor, kind, payment_method_id
                      FROM billing_charge_attempts a
                     WHERE tenant_id = ? AND (kind IN ('first', 'recovery', 'card_verify')
                           OR (kind = 'proration' AND """
                    + com.traceability.billing.plan.BillingPlanChangeService.HOSTED_SQL + """
                    ))
                     ORDER BY created_at DESC, id DESC LIMIT 1
                    """, tenantId);
            Map<String, Object> out = new LinkedHashMap<>();
            if (rows.isEmpty()) {
                out.put("status", "none");
                return out;
            }
            Map<String, Object> r = rows.get(0);
            out.put("attemptId", r.get("id").toString());
            out.put("status", publicStatus((String) r.get("status")));
            out.put("planCode", r.get("plan_code"));
            out.put("interval", r.get("interval"));
            out.put("amountMinor", r.get("amount_minor"));
            if ("recovery".equals(r.get("kind"))) out.put("kind", "recovery");   // S6a: absent for a first payment
            if ("proration".equals(r.get("kind"))) out.put("kind", "upgrade");   // a hosted upgrade (2026-12-11)
            if ("card_verify".equals(r.get("kind"))) {
                out.put("kind", "card_update");
                if (r.get("payment_method_id") != null) {
                    jdbc.queryForList("SELECT brand, last4 FROM billing_payment_methods WHERE id = ? AND tenant_id = ?",
                            r.get("payment_method_id"), tenantId).stream().findFirst().ifPresent(c -> {
                                Map<String, Object> card = new LinkedHashMap<>();
                                if (c.get("brand") != null) card.put("brand", c.get("brand"));
                                if (c.get("last4") != null) card.put("last4", c.get("last4"));
                                out.put("card", card);
                            });
                }
            }
            return out;
        });
    }

    /** What the owner's screens may know about an attempt — never a reference, session id or code. */
    static String publicStatus(String status) {
        return switch (status) {
            case "pending", "queued" -> "confirming";
            case "succeeded" -> "active";
            case "declined" -> "declined";
            case "expired" -> "expired";
            case "failed" -> "failed";
            default -> "checking";   // failed_ambiguous, needs_review
        };
    }

    private static Map<String, Object> planView(Map<String, Object> r) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("code", r.get("code"));
        p.put("interval", r.get("interval"));
        p.put("amountMinor", r.get("amount_minor"));
        try {
            p.put("limits", JSON.readTree((String) r.get("limits")));
            p.put("features", JSON.readTree((String) r.get("features")));
        } catch (Exception e) {
            throw new IllegalStateException("billing_plans JSON unreadable");
        }
        return p;
    }

    private Plan plan(String code, String interval) {
        List<Plan> rows = jdbc.query("""
                SELECT code, interval, version, amount_minor FROM billing_plans
                 WHERE active AND code = ? AND interval = ? ORDER BY version DESC LIMIT 1
                """, (rs, i) -> new Plan(rs.getString("code"), rs.getString("interval"), rs.getInt("version"),
                rs.getLong("amount_minor")), code, interval);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private InFlight inFlight(UUID tenantId) {
        List<InFlight> rows = jdbc.query("""
                SELECT id, status, plan_code, interval, session_url, session_expires_at
                  FROM billing_charge_attempts
                 WHERE tenant_id = ? AND kind = 'first' AND status IN ('pending', 'failed_ambiguous', 'needs_review')
                """, (rs, i) -> new InFlight(rs.getObject("id", UUID.class), rs.getString("status"),
                rs.getString("plan_code"), rs.getString("interval"), rs.getString("session_url"),
                rs.getObject("session_expires_at", OffsetDateTime.class)), tenantId);
        return rows.isEmpty() ? null : rows.get(0);
    }
}
