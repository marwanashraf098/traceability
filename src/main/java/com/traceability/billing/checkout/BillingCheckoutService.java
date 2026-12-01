package com.traceability.billing.checkout;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.traceability.billing.kashier.CustomerReferences;
import com.traceability.billing.kashier.KashierAmount;
import com.traceability.billing.kashier.KashierClient;
import com.traceability.billing.kashier.KashierException;
import com.traceability.billing.kashier.KashierProvider;
import com.traceability.billing.kashier.MerchantOrderIds;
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

    public BillingCheckoutService(KashierProvider provider, BillingKashier kashier, BillingActivationService activation,
                                  JdbcTemplate jdbc, PlatformTransactionManager txm,
                                  @Value("${traced.billing.checkout.session-minutes:30}") long sessionMinutes) {
        this.provider = provider;
        this.kashier = kashier;
        this.activation = activation;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txm);
        this.sessionLength = Duration.ofMinutes(sessionMinutes);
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
                    + "ON CONFLICT DO NOTHING", tenantId, mode, CustomerReferences.forTenant(tenantId));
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
            tx.executeWithoutResult(s -> markSessionFailed(tenantId, attemptId, userId));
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

    private void markSessionFailed(UUID tenantId, UUID attemptId, UUID userId) {
        int n = jdbc.update("""
                UPDATE billing_charge_attempts
                   SET status = 'failed', response_code = 'session_not_created', settled_at = now(), settled_by = 'system'
                 WHERE id = ? AND status = 'pending'
                """, attemptId);
        if (n == 1) {
            ObjectNode d = JSON.createObjectNode();
            d.put("attempt_id", attemptId.toString());
            d.put("code", "session_not_created");
            jdbc.update("INSERT INTO billing_events (tenant_id, type, actor_type, details) "
                    + "VALUES (?, 'first_payment_failed', 'system', ?::jsonb)", tenantId, d.toString());
        }
    }

    private static String description(Plan p) {
        String name = Character.toUpperCase(p.code().charAt(0)) + p.code().substring(1);
        return "Traced " + name + " — " + ("year".equals(p.interval()) ? "yearly" : "monthly");
    }

    // ── reads ───────────────────────────────────────────────────────────────────

    /** The Billing page: current plan, the plans on sale, an open checkout. */
    public Map<String, Object> overview() {
        UUID tenantId = TenantContext.require();
        return tx.execute(s -> {
            Map<String, Object> out = new LinkedHashMap<>();
            Map<String, Object> sub = new LinkedHashMap<>();
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    SELECT state, plan_code, interval, current_period_end, trial_ends_at
                      FROM billing_subscriptions WHERE tenant_id = ?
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
            }
            out.put("subscription", sub);
            out.put("plans", jdbc.queryForList("""
                    SELECT DISTINCT ON (code, interval) code, interval, amount_minor, limits::text AS limits,
                           features::text AS features
                      FROM billing_plans WHERE active
                     ORDER BY code, interval, version DESC
                    """).stream().map(BillingCheckoutService::planView).toList());
            InFlight open = inFlight(tenantId);
            if (open != null) {
                Map<String, Object> c = new LinkedHashMap<>();
                c.put("attemptId", open.id().toString());
                c.put("status", publicStatus(open.status()));
                c.put("planCode", open.planCode());
                c.put("interval", open.interval());
                out.put("checkout", c);
            }
            return out;
        });
    }

    /** The return page's poll: the tenant's newest first-payment attempt. */
    public Map<String, Object> current() {
        UUID tenantId = TenantContext.require();
        return tx.execute(s -> {
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    SELECT id, status, plan_code, interval, amount_minor
                      FROM billing_charge_attempts
                     WHERE tenant_id = ? AND kind = 'first'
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
