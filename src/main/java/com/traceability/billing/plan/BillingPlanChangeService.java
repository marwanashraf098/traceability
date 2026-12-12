package com.traceability.billing.plan;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.traceability.billing.BillingCardCipher;
import com.traceability.billing.BillingPeriods;
import com.traceability.billing.BillingRollout;
import com.traceability.billing.BillingActor;
import com.traceability.billing.BillingSubscriptionWriter;
import com.traceability.billing.BillingSubscriptionWriter.Plan;
import com.traceability.billing.kashier.KashierAmount;
import com.traceability.billing.kashier.KashierClient;
import com.traceability.billing.kashier.KashierProvider;
import com.traceability.billing.kashier.MerchantOrderIds;
import com.traceability.billing.receipt.BillingReceipts;
import com.traceability.billing.recovery.BillingNotices;
import com.traceability.billing.renewal.BillingRenewalAlerter;
import com.traceability.billing.renewal.BillingRenewalKashier;
import com.traceability.billing.renewal.BillingRenewalService;
import com.traceability.billing.renewal.BillingRenewalService.Verdict;
import com.traceability.billing.renewal.BillingRenewalSettings;
import com.traceability.billing.renewal.RenewalClassification;
import com.traceability.tenancy.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Kashier S7a — THE plan-change engine (approved 2026-12-03): immediate prorated upgrades, scheduled downgrades /
 * interval changes, cancel at period end, and "Undo". The rules (what a change is, how much it costs) are
 * {@link PlanChangeRules}; every write of {@code billing_subscriptions} goes through {@link BillingSubscriptionWriter}.
 *
 * <p><b>Upgrade = claim before call</b> (the S5 renewal pattern, kind {@code 'proration'}):
 * <ol>
 *   <li>Transaction 1 (runAs tenant, the tenant's {@code :billing-checkout} advisory lock — the same key as checkout,
 *       renewal and Pay now): the subscription must be {@code active} in the running mode, its period not yet ended,
 *       no payment of the tenant in flight; the amount is recomputed NOW and must equal what the owner confirmed
 *       (else QUOTE_CHANGED); a 'proration' attempt 'pending' with no {@code send_started_at}, a NEW
 *       {@link MerchantOrderIds} reference, the active card, the plan it leaves and the span it pays for. The unique
 *       "one proration in flight per tenant" index makes a second claim impossible. Under 5 EGP nothing is claimed:
 *       the plan switches for free in this transaction.</li>
 *   <li>Transaction 2: {@code send_started_at} stamped by a conditional UPDATE — the one-sender guard.</li>
 *   <li>No transaction: the card is decrypted in memory and {@code payWithToken} is called ONCE.</li>
 *   <li>Classified by {@link RenewalClassification} and settled ONLY from the exact-reference order lookup
 *       ({@link #settleByLookup}, the same {@link BillingRenewalService#judge} reading). The plan switches only in the
 *       transaction that marks the attempt succeeded. Declined → the attempt is declined, the subscription is
 *       UNTOUCHED (never past_due: the current period is already paid). Ambiguous → failed_ambiguous, never re-sent;
 *       the reconciler / webhook settle it.</li>
 * </ol>
 *
 * <p>No refund path exists, anywhere (PlanChangeNoRefundTest). The card token lives only in {@link #send}'s memory.
 */
@Component
public class BillingPlanChangeService {

    private static final Logger log = LoggerFactory.getLogger(BillingPlanChangeService.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> OPEN = Set.of("pending", "failed_ambiguous");
    static final Set<String> IN_FLIGHT = Set.of("pending", "failed_ambiguous", "needs_review");

    public enum Outcome { NOTHING, DRY_RUN, UPGRADED, UPGRADED_FREE, DECLINED, FAILED, AMBIGUOUS, NEEDS_REVIEW, WAITING }

    /** A quote — what the owner is shown and must confirm. */
    public record Quote(PlanChangeRules.Kind kind, Plan from, Plan to, long newPriceMinor, long chargeMinor,
                        long creditMinor, boolean free, int daysLeft, int daysTotal, OffsetDateTime effectiveAt,
                        OffsetDateTime periodEnd, boolean hosted, OffsetDateTime renewsAt) {}

    record Sub(UUID id, String state, String mode, Plan plan, OffsetDateTime periodStart, OffsetDateTime periodEnd,
               boolean cancelAtPeriodEnd, String scheduledPlanCode) {}

    record Attempt(UUID id, UUID tenantId, String status, String mode, long amountMinor, String currency, String ref,
                   String transactionId, OffsetDateTime sendStartedAt, UUID paymentMethodId, UUID subscriptionId,
                   Plan to, Plan from, OffsetDateTime fromPeriodEnd, OffsetDateTime coversFrom,
                   OffsetDateTime coversTo, String sessionId, OffsetDateTime sessionExpiresAt,
                   OffsetDateTime createdAt) {
        /** {@link #HOSTED_SQL} in Java: paid on Kashier's hosted page, never with a saved card's token. */
        boolean hosted() {
            return sessionId != null || paymentMethodId == null;
        }
    }

    /**
     * A hosted upgrade (2026-12-11): a 'proration' attempt paid on Kashier's hosted page instead of with the saved card —
     * claimed with NO payment method (the token path always names its card) and, once Kashier made the page, carrying
     * its session. THE test, in SQL (alias {@code a}); {@link Attempt#hosted} is the same in Java.
     */
    public static final String HOSTED_SQL = "(a.kashier_session_id IS NOT NULL OR a.payment_method_id IS NULL)";

    /** The owner's answer after an upgrade. {@code redirectUrl}: the hosted page to open (status "redirect"). */
    public record UpgradeResult(String status, UUID attemptId, String redirectUrl) {
        public UpgradeResult(String status, UUID attemptId) {
            this(status, attemptId, null);
        }
    }

    private static final Set<String> SESSION_OVER = Set.of("FAILED", "EXPIRED", "CANCELLED", "CANCELED");
    /** A reused hosted page must still have this long to run (the checkout's margin). */
    private static final java.time.Duration REUSE_MARGIN = java.time.Duration.ofMinutes(2);

    private final BillingRenewalKashier kashier;
    private final KashierProvider provider;
    private final BillingCardCipher cipher;
    private final BillingRollout rollout;
    private final PlanChangeSettings settings;
    private final BillingRenewalSettings renewalSettings;
    private final BillingRenewalAlerter alerter;
    private final BillingReceipts receipts;
    private final BillingNotices notices;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    /** Kashier S7b — the keep step / restore (optional: a hand-built instance has none). */
    private com.traceability.billing.keep.PlanKeepHook keepHook;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPlanKeepHook(com.traceability.billing.keep.PlanKeepHook keepHook) {
        this.keepHook = keepHook;
    }

    /** Hosted upgrades — the checkout's Kashier seam (create session / session payment / order lookup). */
    private com.traceability.billing.checkout.BillingKashier sessions;
    private java.time.Duration sessionLength = java.time.Duration.ofMinutes(30);
    private java.time.Duration expiryGrace = java.time.Duration.ofSeconds(120);
    private java.time.Duration sessionlessTimeout = java.time.Duration.ofSeconds(300);

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setSessions(com.traceability.billing.checkout.BillingKashier sessions) {
        this.sessions = sessions;
    }

    @org.springframework.beans.factory.annotation.Autowired
    void setSessionTimes(
            @org.springframework.beans.factory.annotation.Value("${traced.billing.checkout.session-minutes:30}") long minutes,
            @org.springframework.beans.factory.annotation.Value("${traced.billing.checkout.expiry-grace-seconds:120}") long grace,
            @org.springframework.beans.factory.annotation.Value("${traced.billing.checkout.sessionless-timeout-seconds:300}") long sessionless) {
        this.sessionLength = java.time.Duration.ofMinutes(minutes);
        this.expiryGrace = java.time.Duration.ofSeconds(grace);
        this.sessionlessTimeout = java.time.Duration.ofSeconds(sessionless);
    }


    public BillingPlanChangeService(BillingRenewalKashier kashier, KashierProvider provider, BillingCardCipher cipher,
                                    BillingRollout rollout, PlanChangeSettings settings,
                                    BillingRenewalSettings renewalSettings, BillingRenewalAlerter alerter,
                                    BillingReceipts receipts, BillingNotices notices, JdbcTemplate jdbc,
                                    PlatformTransactionManager txm) {
        this.kashier = kashier;
        this.provider = provider;
        this.cipher = cipher;
        this.rollout = rollout;
        this.settings = settings;
        this.renewalSettings = renewalSettings;
        this.alerter = alerter;
        this.receipts = receipts;
        this.notices = notices;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txm);
    }

    String runningMode() {
        return provider.config().mode().name().toLowerCase(Locale.ROOT);
    }

    // ── status + quote ─────────────────────────────────────────────────────────

    /** GET /billing/plan-change: the scheduled change / cancel and the latest upgrade charge's public status. */
    public Map<String, Object> status(UUID tenantId) {
        return TenantContext.runAs(tenantId, () -> tx.execute(s -> {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("dryRun", settings.dryRun());
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    SELECT state, plan_code, interval, current_period_end, cancel_at_period_end, cancel_source,
                           scheduled_plan_code, scheduled_interval, scheduled_plan_version
                      FROM billing_subscriptions WHERE tenant_id = ?
                    """, tenantId);
            if (!rows.isEmpty()) {
                Map<String, Object> r = rows.get(0);
                Object end = r.get("current_period_end");
                if (Boolean.TRUE.equals(r.get("cancel_at_period_end")) && end != null) {
                    Map<String, Object> c = new LinkedHashMap<>();
                    c.put("effectiveAt", odt(end).toInstant().toString());
                    c.put("source", r.get("cancel_source"));
                    out.put("cancel", c);
                }
                if (r.get("scheduled_plan_code") != null && end != null) {
                    Map<String, Object> c = new LinkedHashMap<>();
                    c.put("planCode", r.get("scheduled_plan_code"));
                    c.put("interval", r.get("scheduled_interval"));
                    c.put("effectiveAt", odt(end).toInstant().toString());
                    Long price = price(new Plan((String) r.get("scheduled_plan_code"), (String) r.get("scheduled_interval"),
                            ((Number) r.get("scheduled_plan_version")).intValue()));
                    if (price != null) c.put("amountMinor", price);
                    out.put("scheduled", c);
                }
            }
            List<Map<String, Object>> last = jdbc.queryForList("""
                    SELECT id, status, plan_code, interval, amount_minor, created_at FROM billing_charge_attempts
                     WHERE tenant_id = ? AND kind = 'proration' ORDER BY created_at DESC, id DESC LIMIT 1
                    """, tenantId);
            if (!last.isEmpty()) {
                Map<String, Object> a = last.get(0);
                Map<String, Object> u = new LinkedHashMap<>();
                u.put("attemptId", a.get("id").toString());
                u.put("status", publicStatus((String) a.get("status")));
                u.put("planCode", a.get("plan_code"));
                u.put("interval", a.get("interval"));
                u.put("amountMinor", a.get("amount_minor"));
                out.put("upgrade", u);
            }
            return out;
        }));
    }

    /** What the owner's screens may say about an upgrade charge — never a reference or code. */
    static String publicStatus(String status) {
        return switch (status) {
            case "succeeded" -> "upgraded";
            case "declined" -> "declined";
            case "failed", "expired" -> "not_charged";
            default -> "checking";
        };
    }

    /** Read-only quote of a change to (planCode, interval), at now. Refusals → {@link PlanChangeException}. */
    public Quote quote(UUID tenantId, String planCode, String interval) {
        return TenantContext.runAs(tenantId, () -> tx.execute(s -> {
            Sub sub = loadSub(tenantId, false);
            return quoteFor(tenantId, sub, planCode, interval, OffsetDateTime.now(ZoneOffset.UTC));
        }));
    }

    private Quote quoteFor(UUID tenantId, Sub sub, String planCode, String interval, OffsetDateTime now) {
        if (planCode == null || interval == null || !Set.of("free", "plus", "pro", "max").contains(planCode)
                || !Set.of("month", "year").contains(interval) || ("free".equals(planCode) && !"month".equals(interval))) {
            throw new PlanChangeException(PlanChangeException.Code.INVALID_PLAN);
        }
        if (sub == null || "free".equals(sub.state()) || "trialing".equals(sub.state())) {
            throw new PlanChangeException(PlanChangeException.Code.USE_CHECKOUT);
        }
        if ("past_due".equals(sub.state())) throw new PlanChangeException(PlanChangeException.Code.PAST_DUE);
        if (!rollout.on(tenantId)) throw new PlanChangeException(PlanChangeException.Code.UNAVAILABLE);
        if (!runningMode().equals(sub.mode()) || sub.periodEnd() == null || sub.periodStart() == null) {
            throw new PlanChangeException(PlanChangeException.Code.UNAVAILABLE);
        }
        PlanChangeRules.Kind kind = PlanChangeRules.classify(sub.plan().code(), sub.plan().interval(), planCode, interval);
        if (kind == PlanChangeRules.Kind.NONE) throw new PlanChangeException(PlanChangeException.Code.NO_CHANGE);
        if (kind == PlanChangeRules.Kind.CANCEL) {
            return new Quote(kind, sub.plan(), null, 0, 0, 0, true, 0, 0, sub.periodEnd(), sub.periodEnd(), false,
                    sub.periodEnd());
        }
        Plan to = latest(planCode, interval);
        if (to == null) throw new PlanChangeException(PlanChangeException.Code.INVALID_PLAN);
        long newPrice = price(to);
        if (kind == PlanChangeRules.Kind.SCHEDULED) {
            return new Quote(kind, sub.plan(), to, newPrice, 0, 0, true, 0, 0, sub.periodEnd(), sub.periodEnd(), false,
                    sub.periodEnd());
        }
        if (!now.isBefore(sub.periodEnd())) throw new PlanChangeException(PlanChangeException.Code.RENEWAL_IN_PROGRESS);
        Long oldPrice = price(sub.plan());
        if (oldPrice == null) throw new PlanChangeException(PlanChangeException.Code.UNAVAILABLE);
        PlanChangeRules.Days d = PlanChangeRules.days(sub.periodStart(), sub.periodEnd(), now);
        PlanChangeRules.Amount amount = kind == PlanChangeRules.Kind.UPGRADE
                ? PlanChangeRules.upgrade(oldPrice, newPrice, d)
                : PlanChangeRules.intervalUpgrade(oldPrice, newPrice, d);
        boolean yearly = kind == PlanChangeRules.Kind.INTERVAL_UPGRADE;
        OffsetDateTime renewsAt = yearly ? BillingPeriods.boundary(now, to.interval(), 1) : sub.periodEnd();
        return new Quote(kind, sub.plan(), to, newPrice, amount.free() ? 0 : amount.chargeMinor(), amount.creditMinor(),
                amount.free(), d.left(), d.total(), now, sub.periodEnd(),
                !amount.free() && hosted(tenantId, sub.mode()), renewsAt);
    }

    // ── upgrade (immediate, prorated) ───────────────────────────────────────────

    record Claim(UUID attemptId, boolean free, Quote quote, boolean hosted, String redirectUrl, String ref,
                 String mode) {
        Claim(UUID attemptId, boolean free, Quote quote) {
            this(attemptId, free, quote, false, null, null, null);
        }
    }

    /**
     * The owner's "Upgrade": claim → stamp → ONE charge → settle. {@code expectedAmountMinor}: what the owner was
     * shown; a different amount now refuses (QUOTE_CHANGED). The plan switches only when Kashier confirms the payment.
     */
    public UpgradeResult upgrade(UUID tenantId, UUID userId, String planCode, String interval, long expectedAmountMinor) {
        if (!provider.available()) throw new PlanChangeException(PlanChangeException.Code.UNAVAILABLE);
        String mode = runningMode();
        // A hosted upgrade whose page already ran out is settled first (Kashier read, no transaction open), so the
        // owner can start again right away instead of waiting for the reconciler (the checkout's rule).
        UUID stale = TenantContext.runAs(tenantId, () -> tx.execute(s -> jdbc.queryForList(
                "SELECT a.id FROM billing_charge_attempts a WHERE a.tenant_id = ? AND a.kind = 'proration' "
                        + "AND a.status = 'pending' AND " + HOSTED_SQL + " AND a.session_expires_at < now()",
                UUID.class, tenantId).stream().findFirst().orElse(null)));
        if (stale != null) {
            try {
                settleHosted(tenantId, stale, "upgrade");
            } catch (RuntimeException e) {
                log.info("billing hosted upgrade: settling the expired attempt failed ({}) — refusing",
                        e.getClass().getSimpleName());
            }
        }
        Claim c = TenantContext.runAs(tenantId, () -> tx.execute(s ->
                claim(tenantId, userId, planCode, interval, expectedAmountMinor, mode)));
        if (c == null) return new UpgradeResult("dry_run", null);
        if (c.free()) return new UpgradeResult("upgraded", null);
        if (c.hosted()) {
            return c.redirectUrl() != null ? new UpgradeResult("redirect", c.attemptId(), c.redirectUrl())
                    : openHostedPage(tenantId, c);
        }
        Outcome o = send(tenantId, c.attemptId(), "owner");
        String status = switch (o) {
            case UPGRADED, UPGRADED_FREE -> "upgraded";
            case DECLINED -> "declined";
            case FAILED -> "not_charged";
            default -> "checking";
        };
        return new UpgradeResult(status, c.attemptId());
    }

    private Claim claim(UUID tenantId, UUID userId, String planCode, String interval, long expectedAmountMinor,
                        String mode) {
        lockTenant(tenantId);
        Sub sub = loadSub(tenantId, true);
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        Quote q = quoteFor(tenantId, sub, planCode, interval, now);
        if (q.kind() != PlanChangeRules.Kind.UPGRADE && q.kind() != PlanChangeRules.Kind.INTERVAL_UPGRADE) {
            throw new PlanChangeException(PlanChangeException.Code.NOT_AN_UPGRADE);
        }
        // Hosted upgrade: one open page per store (the checkout's 30-minute rule) — the same plan and amount reuse it
        // (a double click, a second tab); anything else waits for it.
        List<Map<String, Object>> openHosted = jdbc.queryForList(
                "SELECT a.id, a.plan_code, a.interval, a.amount_minor, a.session_url, a.session_expires_at "
                        + "FROM billing_charge_attempts a WHERE a.tenant_id = ? AND a.kind = 'proration' "
                        + "AND a.status = 'pending' AND " + HOSTED_SQL, tenantId);
        if (!openHosted.isEmpty()) {
            Map<String, Object> o = openHosted.get(0);
            Object exp = o.get("session_expires_at");
            boolean usable = o.get("session_url") != null && exp != null
                    && odt(exp).toInstant().isAfter(Instant.now().plus(REUSE_MARGIN));
            if (usable && q.to().code().equals(o.get("plan_code")) && q.to().interval().equals(o.get("interval"))
                    && ((Number) o.get("amount_minor")).longValue() == expectedAmountMinor) {
                return new Claim((UUID) o.get("id"), false, q, true, (String) o.get("session_url"), null, sub.mode());
            }
            throw new PlanChangeException(PlanChangeException.Code.UPGRADE_IN_PROGRESS);
        }
        Integer inFlight = jdbc.queryForObject("""
                SELECT count(*) FROM billing_charge_attempts
                 WHERE tenant_id = ? AND status IN ('pending', 'failed_ambiguous', 'needs_review')
                """, Integer.class, tenantId);
        if (inFlight != null && inFlight > 0) throw new PlanChangeException(PlanChangeException.Code.PAYMENT_IN_PROGRESS);
        if (q.chargeMinor() != expectedAmountMinor) throw new PlanChangeException(PlanChangeException.Code.QUOTE_CHANGED);
        Integer declinedToday = jdbc.queryForObject("""
                SELECT count(*) FROM billing_charge_attempts
                 WHERE tenant_id = ? AND kind = 'proration' AND status = 'declined' AND created_at >= ?
                """, Integer.class, tenantId, cairoDayStart(now.toInstant()));
        if (declinedToday != null && declinedToday >= settings.declinedDailyCap()) {
            throw new PlanChangeException(PlanChangeException.Code.UPGRADE_LIMIT);
        }
        if (settings.dryRun()) {
            log.info("plan change DRY RUN tenant={} upgrade {}:{} → {}:{} would charge amount_minor={} free={} days={}/{}",
                    tenantId, q.from().code(), q.from().interval(), q.to().code(), q.to().interval(), q.chargeMinor(),
                    q.free(), q.daysLeft(), q.daysTotal());
            return null;
        }
        BillingSubscriptionWriter writer = new BillingSubscriptionWriter(jdbc);
        if (q.free()) {
            // Under 5 EGP: switched with no charge (never an interval upgrade — a year always costs more).
            if (!writer.applyUpgrade(tenantId, sub.id(), q.from(), q.to(), sub.periodEnd())) {
                throw new PlanChangeException(PlanChangeException.Code.UNAVAILABLE);
            }
            if (keepHook != null) keepHook.upgraded(tenantId);
            ObjectNode d = planDetails(q);
            d.put("charged_minor", 0);
            d.put("reason", "under_minimum");
            d.put("days_left", q.daysLeft());
            d.put("days_total", q.daysTotal());
            userLedger(tenantId, sub.id(), "plan_upgraded", userId, d);
            log.info("plan upgraded free (under 5 EGP) tenant={} {} → {}", tenantId, q.from().code(), q.to().code());
            return new Claim(null, true, q);
        }
        if (hosted(tenantId, sub.mode())) {
            if (q.chargeMinor() > provider.config().maxAmountMinor()) {
                throw new PlanChangeException(PlanChangeException.Code.UNAVAILABLE);
            }
            return claimHosted(tenantId, userId, sub, q, now);
        }
        List<UUID> pm = jdbc.queryForList("SELECT id FROM billing_payment_methods WHERE tenant_id = ? AND mode = ? "
                + "AND status = 'active'", UUID.class, tenantId, sub.mode());
        if (pm.isEmpty()) throw new PlanChangeException(PlanChangeException.Code.NO_SAVED_CARD);
        List<String> customer = jdbc.queryForList("SELECT customer_reference FROM billing_customers WHERE tenant_id = ? "
                + "AND mode = ?", String.class, tenantId, sub.mode());
        if (customer.isEmpty()) throw new PlanChangeException(PlanChangeException.Code.UNAVAILABLE);
        if (q.chargeMinor() > provider.config().maxAmountMinor()) {
            throw new PlanChangeException(PlanChangeException.Code.UNAVAILABLE);
        }

        boolean yearly = q.kind() == PlanChangeRules.Kind.INTERVAL_UPGRADE;
        OffsetDateTime coversFrom = now;
        OffsetDateTime coversTo = yearly ? BillingPeriods.boundary(now, q.to().interval(), 1) : sub.periodEnd();
        UUID attemptId = UUID.randomUUID();
        String ref = MerchantOrderIds.generate(tenantId, attemptId);
        try {
            jdbc.update("""
                    INSERT INTO billing_charge_attempts
                        (id, tenant_id, kind, merchant_order_id, amount_minor, mode, status, plan_code, interval,
                         plan_version, payment_method_id, created_by, subscription_id, from_plan_code, from_interval,
                         from_plan_version, from_period_end, covers_from, covers_to, days_left, days_total, credit_minor)
                    VALUES (?, ?, 'proration', ?, ?, ?, 'pending', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, attemptId, tenantId, ref, q.chargeMinor(), sub.mode(), q.to().code(), q.to().interval(),
                    q.to().version(), pm.get(0), userId, sub.id(), q.from().code(), q.from().interval(),
                    q.from().version(), sub.periodEnd(), coversFrom, coversTo, q.daysLeft(), q.daysTotal(),
                    q.creditMinor());
        } catch (DuplicateKeyException e) {
            throw new PlanChangeException(PlanChangeException.Code.PAYMENT_IN_PROGRESS);
        }
        ObjectNode d = details(attemptId, ref, q.chargeMinor(), sub.mode(), "owner");
        d.setAll(planDetails(q));
        d.put("days_left", q.daysLeft());
        d.put("days_total", q.daysTotal());
        if (yearly) d.put("credit_minor", q.creditMinor());
        d.put("payment_method_id", pm.get(0).toString());
        userLedger(tenantId, sub.id(), "proration_claimed", userId, d);
        return new Claim(attemptId, false, q);
    }

    // ── hosted upgrade (no usable saved card) ───────────────────────────────────

    /**
     * THE hosted-upgrade rule: the difference is paid on Kashier's hosted page — instead of with the saved card — while
     * Kashier doesn't save cards ({@code KASHIER_SAVE_CARD_ENABLED=false}) or the store has no active card in the
     * subscription's mode. With save card on and an active card, the token path is unchanged.
     */
    boolean hosted(UUID tenantId, String mode) {
        if (!provider.available() || !provider.config().saveCardEnabled()) return true;
        return jdbc.queryForList("SELECT 1 FROM billing_payment_methods WHERE tenant_id = ? AND mode = ? "
                + "AND status = 'active' LIMIT 1", tenantId, mode).isEmpty();
    }

    /**
     * Hosted upgrade, transaction 1 (the caller holds the tenant lock): a 'proration' attempt 'pending' with NO payment
     * method and {@code send_started_at} now (the page goes to the owner; {@link #send} never picks it up), a NEW
     * reference, the plan it leaves and the span it pays for — the same row the token path writes. The one-proration
     * index makes a second claim impossible.
     */
    private Claim claimHosted(UUID tenantId, UUID userId, Sub sub, Quote q, OffsetDateTime now) {
        if (sessions == null) throw new PlanChangeException(PlanChangeException.Code.UNAVAILABLE);
        jdbc.update("INSERT INTO billing_customers (tenant_id, mode, customer_reference) VALUES (?, ?, ?) "
                + "ON CONFLICT (tenant_id, mode) DO NOTHING", tenantId, sub.mode(),
                com.traceability.billing.kashier.CustomerReferences.forTenant(tenantId));
        boolean yearly = q.kind() == PlanChangeRules.Kind.INTERVAL_UPGRADE;
        OffsetDateTime coversTo = yearly ? BillingPeriods.boundary(now, q.to().interval(), 1) : sub.periodEnd();
        UUID attemptId = UUID.randomUUID();
        String ref = MerchantOrderIds.generate(tenantId, attemptId);
        try {
            jdbc.update("""
                    INSERT INTO billing_charge_attempts
                        (id, tenant_id, kind, merchant_order_id, amount_minor, mode, status, send_started_at, plan_code,
                         interval, plan_version, created_by, subscription_id, from_plan_code, from_interval,
                         from_plan_version, from_period_end, covers_from, covers_to, days_left, days_total, credit_minor)
                    VALUES (?, ?, 'proration', ?, ?, ?, 'pending', now(), ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, attemptId, tenantId, ref, q.chargeMinor(), sub.mode(), q.to().code(), q.to().interval(),
                    q.to().version(), userId, sub.id(), q.from().code(), q.from().interval(), q.from().version(),
                    sub.periodEnd(), now, coversTo, q.daysLeft(), q.daysTotal(), q.creditMinor());
        } catch (DuplicateKeyException e) {
            throw new PlanChangeException(PlanChangeException.Code.PAYMENT_IN_PROGRESS);
        }
        ObjectNode d = details(attemptId, ref, q.chargeMinor(), sub.mode(), "owner");
        d.setAll(planDetails(q));
        d.put("days_left", q.daysLeft());
        d.put("days_total", q.daysTotal());
        if (yearly) d.put("credit_minor", q.creditMinor());
        d.put("hosted", true);
        userLedger(tenantId, sub.id(), "proration_claimed", userId, d);
        return new Claim(attemptId, false, q, true, null, ref, sub.mode());
    }

    /**
     * Hosted upgrade, steps 2–3 (the checkout's): NO transaction — Kashier creates the hosted page for the claimed
     * amount (the same session body as a first payment: save-card fields follow KASHIER_SAVE_CARD_ENABLED); then the
     * session is stored. Kashier refused / didn't answer → the attempt is 'failed' (nobody holds a link to that
     * reference) + 502. Nothing here changes the plan: only {@link #settleHosted} does, after Kashier confirms.
     */
    private UpgradeResult openHostedPage(UUID tenantId, Claim c) {
        String customerRef = TenantContext.runAs(tenantId, () -> tx.execute(s -> jdbc.queryForObject(
                "SELECT customer_reference FROM billing_customers WHERE tenant_id = ? AND mode = ?", String.class,
                tenantId, c.mode())));
        Instant expireAt = Instant.now().plus(sessionLength);
        KashierClient.Session session;
        try {
            session = sessions.createSession(new KashierClient.SessionRequest(   // no transaction open here
                    KashierAmount.ofMinor(c.quote().chargeMinor(), provider.config().maxAmountMinor()), c.ref(),
                    customerRef, null, expireAt, description(c.quote().to())));
        } catch (RuntimeException e) {
            TenantContext.runAs(tenantId, () -> tx.execute(s -> {
                int n = jdbc.update("""
                        UPDATE billing_charge_attempts
                           SET status = 'failed', response_code = 'session_not_created', settled_at = now(),
                               settled_by = 'system'
                         WHERE id = ? AND status = 'pending' AND kashier_session_id IS NULL
                        """, c.attemptId());
                if (n == 1) {
                    ObjectNode d = details(c.attemptId(), c.ref(), c.quote().chargeMinor(), c.mode(), "owner");
                    d.put("reason", "session_not_created");
                    d.put("hosted", true);
                    com.traceability.billing.checkout.BillingCheckoutService.putKashierRefusal(d, e);
                    UUID subId = jdbc.queryForObject("SELECT subscription_id FROM billing_charge_attempts WHERE id = ?",
                            UUID.class, c.attemptId());
                    ledger(tenantId, subId, "proration_failed", "owner", d);
                }
                return null;
            }));
            log.warn("billing hosted upgrade: Kashier session not created tenant={} attempt={} error={}", tenantId,
                    c.attemptId(), e.getClass().getSimpleName());
            throw new PlanChangeException(PlanChangeException.Code.PAYMENT_PAGE_UNAVAILABLE);
        }
        String url = session.sessionUrl().toString();
        TenantContext.runAs(tenantId, () -> tx.execute(s -> jdbc.update("""
                UPDATE billing_charge_attempts
                   SET kashier_session_id = ?, session_url = ?, session_expires_at = ?
                 WHERE id = ? AND status = 'pending' AND kashier_session_id IS NULL
                """, session.sessionId(), url, OffsetDateTime.ofInstant(expireAt, ZoneOffset.UTC), c.attemptId())));
        log.info("billing hosted upgrade started tenant={} attempt={} {} → {}:{}", tenantId, c.attemptId(),
                c.quote().from().code(), c.quote().to().code(), c.quote().to().interval());
        return new UpgradeResult("redirect", c.attemptId(), url);
    }

    private static String description(Plan to) {
        String name = Character.toUpperCase(to.code().charAt(0)) + to.code().substring(1);
        return "Traced " + name + " — " + ("year".equals(to.interval()) ? "yearly" : "monthly") + " upgrade";
    }

    /**
     * Settles ONE pending hosted upgrade from Kashier's session (the checkout's activation rules; idempotent). Reached
     * through {@link #settleByLookup} — so the webhook read-back ({@link BillingProrationSettleJob}) and the reconciler
     * both settle it. NO transaction is open during a Kashier call.
     * <ul>
     *   <li>PAID with the attempt's exact reference and amount → {@link #succeeded} — the same guarded switch, period,
     *       keep hook, receipt and ledger as the token path (and the card, when Kashier saved one).</li>
     *   <li>PAID but something differs → needs_review (never switched).</li>
     *   <li>Still open → nothing. Over (Kashier says so, or past the expiry + grace) → the order by exact reference:
     *       captured → needs_review; else 'declined' (Kashier says FAILED) or 'expired'. The plan never changes.</li>
     *   <li>No session was ever stored (a crash) → 'failed' after the sessionless timeout.</li>
     * </ul>
     */
    public Outcome settleHosted(UUID tenantId, UUID attemptId, String source) {
        if (!provider.available() || sessions == null) return Outcome.NOTHING;
        Attempt a = TenantContext.runAs(tenantId, () -> tx.execute(s -> loadAttempt(attemptId, false)));
        if (a == null || !a.hosted() || !"pending".equals(a.status())) return Outcome.NOTHING;
        if (!runningMode().equals(a.mode())) return Outcome.NOTHING;
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        if (a.sessionId() == null) {
            if (a.createdAt().plus(sessionlessTimeout).isBefore(now)) {
                return failed(a, "not_sent", "session_not_created", source, Set.of("pending"));
            }
            return Outcome.WAITING;
        }
        KashierClient.SessionPayment p;
        try {
            p = sessions.sessionPayment(a.sessionId());   // no transaction open here
        } catch (RuntimeException e) {
            touch(a);
            return Outcome.WAITING;
        }
        String status = p == null || p.status() == null ? "" : p.status().toUpperCase(Locale.ROOT);
        if ("PAID".equals(status)) {
            List<String> fields = new java.util.ArrayList<>();
            if (!a.ref().equals(p.merchantOrderId())) fields.add("merchant_order_id");
            if (p.amountMinor() == null || p.amountMinor() != a.amountMinor()) fields.add("amount");
            if (!fields.isEmpty()) return needsReview(a, fields, source, Set.of("pending"));
            return succeeded(a, p.transactionId(), p.kashierOrderId(), source, Set.of("pending"), p);
        }
        boolean over = SESSION_OVER.contains(status) || a.sessionExpiresAt().plus(expiryGrace).isBefore(now);
        if (!over) {
            touch(a);
            return Outcome.WAITING;
        }
        KashierClient.OrderLookup order;
        try {
            order = sessions.orderByReference(a.ref());   // no transaction open
        } catch (RuntimeException e) {
            touch(a);
            return Outcome.WAITING;
        }
        if (order == null || order.outcome() == KashierClient.LookupOutcome.AMBIGUOUS) {
            touch(a);
            return Outcome.WAITING;
        }
        if (order.outcome() == KashierClient.LookupOutcome.FOUND && order.order() != null
                && ("CAPTURED".equals(order.order().status())
                    || (order.order().capturedMinor() != null && order.order().capturedMinor() > 0))) {
            return needsReview(a, List.of("captured_but_session_not_paid"), source, Set.of("pending"));
        }
        return "FAILED".equals(status) ? declined(a, null, source, Set.of("pending")) : expired(a, source);
    }

    /** A hosted page that ran out unpaid: 'expired', the subscription untouched. */
    private Outcome expired(Attempt a, String source) {
        Boolean done = TenantContext.runAs(a.tenantId(), () -> tx.execute(s -> {
            Attempt locked = loadAttempt(a.id(), true);
            if (locked == null || !"pending".equals(locked.status())) return false;
            jdbc.update("UPDATE billing_charge_attempts SET status = 'expired', settled_at = now(), settled_by = ? "
                    + "WHERE id = ? AND status = 'pending'", settledBy(source), a.id());
            ledger(a.tenantId(), a.subscriptionId(), "proration_expired", source,
                    details(a.id(), a.ref(), a.amountMinor(), a.mode(), source));
            return true;
        }));
        if (!Boolean.TRUE.equals(done)) return Outcome.NOTHING;
        log.info("billing hosted upgrade expired unpaid tenant={} attempt={} — plan unchanged", a.tenantId(), a.id());
        return Outcome.FAILED;
    }

    /**
     * A hosted upgrade paid with save card ON (the store had no active card): Kashier's session saved the card — kept
     * like a first payment's (encrypted through the cipher, any active card of the mode 'replaced') so the next renewal
     * can charge it. Save card off / no token → nothing saved. Inside the succeeded transaction.
     */
    private UUID saveHostedCard(Attempt a, KashierClient.SessionPayment p) {
        if (p.credentials() == null || !provider.config().saveCardEnabled()) return null;
        UUID pmId = UUID.randomUUID();
        String last4 = p.cardLast4() != null && p.cardLast4().matches("[0-9]{4}") ? p.cardLast4() : null;
        String brand = p.cardBrand() != null && p.cardBrand().length() <= 40 ? p.cardBrand() : null;
        jdbc.update("UPDATE billing_payment_methods SET status = 'replaced' WHERE tenant_id = ? AND mode = ? "
                + "AND status = 'active'", a.tenantId(), a.mode());
        jdbc.update("""
                INSERT INTO billing_payment_methods
                    (id, tenant_id, mode, card_token_encrypted, agreement_id_encrypted, last4, brand, kashier_session_id,
                     exp_month, exp_year)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, pmId, a.tenantId(), a.mode(),
                cipher.encryptCardToken(a.tenantId(), pmId, a.mode(), p.credentials().cardToken()),
                cipher.encryptAgreementId(a.tenantId(), pmId, a.mode(), p.credentials().agreementId()),
                last4, brand, a.sessionId(), p.expMonth(), p.expYear());
        ObjectNode card = JSON.createObjectNode();
        card.put("payment_method_id", pmId.toString());
        card.put("mode", a.mode());
        if (last4 != null) card.put("last4", last4);
        if (brand != null) card.put("brand", brand);
        ledger(a.tenantId(), a.subscriptionId(), "card_saved", "system", card);
        return pmId;
    }

    // ── send (the one Kashier charge) ───────────────────────────────────────────

    private Outcome send(UUID tenantId, UUID attemptId, String source) {
        record Prepared(Attempt a, String tokenEnc, String agreementEnc, String customerRef) {}
        Prepared p = TenantContext.runAs(tenantId, () -> tx.execute(s -> {
            int n = jdbc.update("UPDATE billing_charge_attempts SET send_started_at = clock_timestamp() "
                    + "WHERE id = ? AND kind = 'proration' AND status = 'pending' AND send_started_at IS NULL "
                    + "AND payment_method_id IS NOT NULL AND kashier_session_id IS NULL", attemptId);
            if (n != 1) return null;   // not ours to send (already sent, or settled)
            Attempt a = loadAttempt(attemptId, false);
            Map<String, Object> card = jdbc.queryForMap("SELECT card_token_encrypted, agreement_id_encrypted "
                    + "FROM billing_payment_methods WHERE id = ? AND tenant_id = ?", a.paymentMethodId(), tenantId);
            String customer = jdbc.queryForObject("SELECT customer_reference FROM billing_customers WHERE tenant_id = ? "
                    + "AND mode = ?", String.class, tenantId, a.mode());
            return new Prepared(a, (String) card.get("card_token_encrypted"), (String) card.get("agreement_id_encrypted"),
                    customer);
        }));
        if (p == null) return Outcome.NOTHING;
        Attempt a = p.a();
        KashierClient.PaymentResult result;
        try {
            KashierAmount amount = KashierAmount.ofMinor(a.amountMinor(), provider.config().maxAmountMinor());
            KashierClient.CardCredentials card = new KashierClient.CardCredentials(
                    cipher.decryptCardToken(tenantId, a.paymentMethodId(), a.mode(), p.tokenEnc()),
                    cipher.decryptAgreementId(tenantId, a.paymentMethodId(), a.mode(), p.agreementEnc()));
            result = kashier.pay(a.ref(), amount, card, p.customerRef());   // ONE attempt, no transaction open
        } catch (RuntimeException e) {
            log.warn("billing proration send failed unexpectedly tenant={} attempt={} error={}", tenantId, attemptId,
                    e.getClass().getSimpleName());
            result = null;   // may or may not have left: never re-sent, settled by reference
        }
        return record(a, result, source);
    }

    private Outcome record(Attempt a, KashierClient.PaymentResult r, String source) {
        RenewalClassification.Kind kind = RenewalClassification.of(r);
        String code = r == null ? null : r.code();
        log.info("billing proration sent tenant={} attempt={} result={} code={} source={}", a.tenantId(), a.id(), kind,
                code, source);
        return switch (kind) {
            case CAPTURED -> {
                String txId = r.transactionId();
                TenantContext.runAs(a.tenantId(), () -> tx.execute(s -> jdbc.update("""
                        UPDATE billing_charge_attempts
                           SET transaction_id = COALESCE(transaction_id, ?), kashier_order_id = COALESCE(kashier_order_id, ?),
                               response_code = ?
                         WHERE id = ? AND status = 'pending'
                        """, txId, r.kashierOrderId(), code, a.id())));
                yield settleByLookup(a.tenantId(), a.id(), txId, source);
            }
            case AMBIGUOUS -> ambiguous(a, code, source);
            case NOT_SENT -> failed(a, "not_sent", code, source, Set.of("pending"));
            case REJECTED -> failed(a, "rejected", code, source, Set.of("pending"));
            case CARD_DECLINED -> declined(a, code, source, OPEN);
        };
    }

    // ── settle by the exact-reference lookup (response, reconciler, webhook) ───────

    /** Settles one OPEN proration attempt from Kashier's order for its exact reference. Idempotent. */
    public Outcome settleByLookup(UUID tenantId, UUID attemptId, String knownTxId, String source) {
        if (!provider.available()) return Outcome.NOTHING;
        Attempt a = TenantContext.runAs(tenantId, () -> tx.execute(s -> loadAttempt(attemptId, false)));
        if (a == null || !OPEN.contains(a.status())) return Outcome.NOTHING;
        if (a.hosted()) return settleHosted(tenantId, attemptId, source);   // paid on the hosted page: its session decides
        if ("pending".equals(a.status()) && a.sendStartedAt() == null) return Outcome.NOTHING;
        if (!runningMode().equals(a.mode())) return Outcome.NOTHING;
        KashierClient.OrderLookup lookup;
        try {
            lookup = kashier.orderByReference(a.ref());   // no transaction open here
        } catch (RuntimeException e) {
            touch(a);
            return Outcome.WAITING;
        }
        if (lookup == null || lookup.outcome() == KashierClient.LookupOutcome.AMBIGUOUS) {
            touch(a);
            return Outcome.WAITING;
        }
        if (lookup.outcome() == KashierClient.LookupOutcome.NOT_FOUND || lookup.order() == null) {
            if (a.sendStartedAt().plus(renewalSettings.notFoundWindow()).isBefore(OffsetDateTime.now(ZoneOffset.UTC))) {
                return needsReview(a, List.of("not_found_at_kashier"), source, OPEN);
            }
            touch(a);
            return Outcome.WAITING;
        }
        Verdict v = BillingRenewalService.judge(a.ref(), a.amountMinor(), a.currency(), a.transactionId(),
                lookup.order(), knownTxId);
        return switch (v.kind()) {
            case CAPTURED -> succeeded(a, v.txId(), v.kashierOrderId(), source, OPEN, null);
            case CAPTURED_MISMATCH -> needsReview(a, v.fields(), source, OPEN);
            case CARD_DECLINED -> declined(a, v.code(), source, OPEN);
            case REJECTED -> failed(a, "rejected", v.code(), source, OPEN);
            case IN_PROGRESS -> {
                touch(a);
                yield Outcome.WAITING;
            }
        };
    }

    /** Claimed but never stamped (a crash between the claim and the send): provably never sent → failed. */
    public Outcome failNeverSent(UUID tenantId, UUID attemptId) {
        if (!provider.available()) return Outcome.NOTHING;
        Attempt a = TenantContext.runAs(tenantId, () -> tx.execute(s -> loadAttempt(attemptId, false)));
        if (a == null || !"pending".equals(a.status()) || a.sendStartedAt() != null || !runningMode().equals(a.mode())) {
            return Outcome.NOTHING;
        }
        return failed(a, "not_sent", "never_sent", "reconcile", Set.of("pending"));
    }

    // ── guarded writes ─────────────────────────────────────────────────────────

    /** The ONE path to a switched plan after a charge: in the transaction that marks the attempt succeeded. */
    private Outcome succeeded(Attempt a, String txId, String kashierOrderId, String source, Set<String> from,
                              KashierClient.SessionPayment hostedPayment) {
        record Done(boolean switched) {}
        Done done = TenantContext.runAs(a.tenantId(), () -> tx.execute(s -> {
            Attempt locked = loadAttempt(a.id(), true);
            if (locked == null || !from.contains(locked.status())) return null;
            jdbc.queryForList("SELECT id FROM billing_subscriptions WHERE id = ? FOR UPDATE", a.subscriptionId());
            BillingSubscriptionWriter writer = new BillingSubscriptionWriter(jdbc);
            boolean yearly = !a.from().interval().equals(a.to().interval());
            boolean switched;
            UUID periodId = null;
            if (yearly) {
                switched = writer.applyIntervalUpgrade(a.tenantId(), a.subscriptionId(), a.from(), a.to(),
                        a.fromPeriodEnd(), a.coversFrom(), a.coversTo());
                if (switched) {
                    periodId = jdbc.queryForObject("""
                            INSERT INTO billing_periods
                                (tenant_id, subscription_id, period_start, period_end, plan_code, interval, plan_version,
                                 amount_minor, status)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'paid') RETURNING id
                            """, UUID.class, a.tenantId(), a.subscriptionId(), a.coversFrom(), a.coversTo(),
                            a.to().code(), a.to().interval(), a.to().version(), a.amountMinor());
                }
            } else {
                switched = writer.applyUpgrade(a.tenantId(), a.subscriptionId(), a.from(), a.to(), a.fromPeriodEnd());
            }
            if (!switched) {
                // Money was taken but the subscription is no longer where the charge expected it: a person decides.
                jdbc.update("""
                        UPDATE billing_charge_attempts
                           SET status = 'needs_review', transaction_id = COALESCE(?, transaction_id),
                               kashier_order_id = COALESCE(?, kashier_order_id)
                         WHERE id = ? AND status = ?
                        """, txId, kashierOrderId, a.id(), locked.status());
                ObjectNode d = details(a.id(), a.ref(), a.amountMinor(), a.mode(), source);
                d.putArray("fields").add("subscription_changed");
                ledger(a.tenantId(), a.subscriptionId(), "proration_needs_review", source, d);
                return new Done(false);
            }
            if (keepHook != null) keepHook.upgraded(a.tenantId());
            UUID savedCard = hostedPayment == null ? null : saveHostedCard(a, hostedPayment);
            jdbc.update("""
                    UPDATE billing_charge_attempts
                       SET status = 'succeeded', payment_method_id = COALESCE(?, payment_method_id),
                           transaction_id = COALESCE(?, transaction_id),
                           kashier_order_id = COALESCE(?, kashier_order_id), period_id = COALESCE(?, period_id),
                           settled_at = now(), settled_by = ?
                     WHERE id = ? AND status = ?
                    """, savedCard, txId, kashierOrderId, periodId, settledBy(source), a.id(), locked.status());
            receipts.issueWithinSettle(s, a.tenantId(), a.id());
            ObjectNode d = details(a.id(), a.ref(), a.amountMinor(), a.mode(), source);
            d.put("from_plan", a.from().code() + ":" + a.from().interval() + ":" + a.from().version());
            d.put("to_plan", a.to().code() + ":" + a.to().interval() + ":" + a.to().version());
            if (periodId != null) d.put("period_id", periodId.toString());
            if (a.hosted()) d.put("hosted", true);
            if (savedCard != null) d.put("payment_method_id", savedCard.toString());
            ledger(a.tenantId(), a.subscriptionId(), "proration_succeeded", source, d);
            ledger(a.tenantId(), a.subscriptionId(), "plan_upgraded", source, d);
            return new Done(true);
        }));
        if (done == null) return Outcome.NOTHING;
        if (!done.switched()) {
            log.warn("billing proration paid but the subscription moved tenant={} attempt={} — needs review", a.tenantId(),
                    a.id());
            alerter.alert("Upgrade paid but the plan did not switch",
                    "tenant " + a.tenantId() + ", attempt " + a.id() + ": the upgrade charge was captured, but the "
                            + "subscription was no longer on the plan / period it was charged for. Nothing was "
                            + "switched; check it (no refund path exists in Traced).");
            return Outcome.NEEDS_REVIEW;
        }
        log.info("billing proration succeeded — plan upgraded tenant={} attempt={} {} → {} source={}", a.tenantId(),
                a.id(), a.from().code(), a.to().code(), source);
        return Outcome.UPGRADED;
    }

    /** A card problem: the attempt is declined; the subscription is untouched (its current period is paid). */
    private Outcome declined(Attempt a, String code, String source, Set<String> from) {
        Boolean done = TenantContext.runAs(a.tenantId(), () -> tx.execute(s -> {
            Attempt locked = loadAttempt(a.id(), true);
            if (locked == null || !from.contains(locked.status())) return false;
            jdbc.update("""
                    UPDATE billing_charge_attempts
                       SET status = 'declined', response_code = COALESCE(?, response_code), settled_at = now(),
                           settled_by = ?
                     WHERE id = ? AND status = ?
                    """, code, settledBy(source), a.id(), locked.status());
            ObjectNode d = details(a.id(), a.ref(), a.amountMinor(), a.mode(), source);
            if (code != null) d.put("code", code);
            ledger(a.tenantId(), a.subscriptionId(), "proration_declined", source, d);
            return true;
        }));
        if (!Boolean.TRUE.equals(done)) return Outcome.NOTHING;
        log.info("billing proration declined tenant={} attempt={} code={} — plan unchanged", a.tenantId(), a.id(), code);
        return Outcome.DECLINED;
    }

    /** Kashier took no money (never sent / rejected on our side): 'failed', subscription untouched; 'rejected' alerts. */
    private Outcome failed(Attempt a, String reason, String code, String source, Set<String> from) {
        Boolean done = TenantContext.runAs(a.tenantId(), () -> tx.execute(s -> {
            Attempt locked = loadAttempt(a.id(), true);
            if (locked == null || !from.contains(locked.status())) return false;
            String stored = safeCode(reason + (code == null ? "" : ":" + code));
            jdbc.update("UPDATE billing_charge_attempts SET status = 'failed', response_code = ?, settled_at = now(), "
                    + "settled_by = ? WHERE id = ? AND status = ?", stored, settledBy(source), a.id(), locked.status());
            ObjectNode d = details(a.id(), a.ref(), a.amountMinor(), a.mode(), source);
            d.put("reason", reason);
            if (code != null) d.put("code", code);
            ledger(a.tenantId(), a.subscriptionId(), "proration_failed", source, d);
            return true;
        }));
        if (!Boolean.TRUE.equals(done)) return Outcome.NOTHING;
        log.warn("billing proration failed tenant={} attempt={} reason={} code={} — plan unchanged", a.tenantId(), a.id(),
                reason, code);
        if ("rejected".equals(reason)) {
            alerter.alert("Upgrade charge rejected by Kashier",
                    "tenant " + a.tenantId() + ", attempt " + a.id() + ": Kashier rejected the upgrade charge (code "
                            + (code == null ? "none" : code) + ") — no money taken, plan unchanged.");
        }
        return Outcome.FAILED;
    }

    private Outcome ambiguous(Attempt a, String code, String source) {
        Boolean done = TenantContext.runAs(a.tenantId(), () -> tx.execute(s -> {
            Attempt locked = loadAttempt(a.id(), true);
            if (locked == null || !"pending".equals(locked.status())) return false;
            jdbc.update("UPDATE billing_charge_attempts SET status = 'failed_ambiguous', "
                    + "response_code = COALESCE(?, response_code) WHERE id = ? AND status = 'pending'", code, a.id());
            ObjectNode d = details(a.id(), a.ref(), a.amountMinor(), a.mode(), source);
            if (code != null) d.put("code", code);
            ledger(a.tenantId(), a.subscriptionId(), "proration_ambiguous", source, d);
            return true;
        }));
        if (!Boolean.TRUE.equals(done)) return Outcome.NOTHING;
        log.warn("billing proration ambiguous tenant={} attempt={} code={} — never re-sent, the reconciler checks it",
                a.tenantId(), a.id(), code);
        return Outcome.AMBIGUOUS;
    }

    private Outcome needsReview(Attempt a, List<String> fields, String source, Set<String> from) {
        Boolean done = TenantContext.runAs(a.tenantId(), () -> tx.execute(s -> {
            Attempt locked = loadAttempt(a.id(), true);
            if (locked == null || !from.contains(locked.status())) return false;
            jdbc.update("UPDATE billing_charge_attempts SET status = 'needs_review' WHERE id = ? "
                    + "AND status IN ('pending', 'failed_ambiguous')", a.id());
            ObjectNode d = details(a.id(), a.ref(), a.amountMinor(), a.mode(), source);
            fields.forEach(d.putArray("fields")::add);
            ledger(a.tenantId(), a.subscriptionId(), "proration_needs_review", source, d);
            return true;
        }));
        if (!Boolean.TRUE.equals(done)) return Outcome.NOTHING;
        log.warn("billing proration needs review tenant={} attempt={} fields={} — left for ops", a.tenantId(), a.id(),
                fields);
        alerter.alert("Upgrade charge needs review",
                "tenant " + a.tenantId() + ", attempt " + a.id() + ": " + String.join(", ", fields)
                        + ". Never charged again automatically; the plan is unchanged until ops resolves it.");
        return Outcome.NEEDS_REVIEW;
    }

    // ── scheduled change / cancel / undo ────────────────────────────────────────

    /** Result of a schedule / cancel / undo: {@code applied} false on a dry run. */
    public record ScheduleResult(boolean applied, OffsetDateTime effectiveAt) {}

    /** A downgrade / yearly → monthly change at the end of the current period, at the version frozen NOW. */
    public ScheduleResult schedule(UUID tenantId, UUID userId, String planCode, String interval) {
        return schedule(tenantId, userId, null, planCode, interval);
    }

    /**
     * Super admin A5b — the same scheduled change on the merchant's behalf (never Free: a cancel is its own action;
     * never an upgrade). Ledger actor admin; the owner's notice says the plan will change, not "you changed".
     * A dry run of plan changes, or a run already applied, refuses ({@link PlanChangeException} UNAVAILABLE).
     */
    public ScheduleResult schedule(UUID tenantId, BillingActor actor, String planCode, String interval) {
        if (actor == null) throw new IllegalArgumentException("actor");
        if ("free".equals(planCode)) throw new PlanChangeException(PlanChangeException.Code.NOT_A_SCHEDULED_CHANGE);
        return schedule(tenantId, null, actor, planCode, interval);
    }

    private ScheduleResult schedule(UUID tenantId, UUID userId, BillingActor actor, String planCode, String interval) {
        return TenantContext.runAs(tenantId, () -> tx.execute(s -> {
            lockTenant(tenantId);
            if (actor != null && (settings.dryRun() || actor.alreadyApplied(jdbc, tenantId))) {
                throw new PlanChangeException(PlanChangeException.Code.UNAVAILABLE);
            }
            Sub sub = loadSub(tenantId, true);
            Quote q = quoteFor(tenantId, sub, planCode, interval, OffsetDateTime.now(ZoneOffset.UTC));
            if (q.kind() == PlanChangeRules.Kind.CANCEL) return cancelLocked(tenantId, userId, sub, "owner");
            if (q.kind() != PlanChangeRules.Kind.SCHEDULED) {
                throw new PlanChangeException(PlanChangeException.Code.NOT_A_SCHEDULED_CHANGE);
            }
            if (settings.dryRun()) {
                log.info("plan change DRY RUN tenant={} would schedule {}:{} → {}:{} at {}", tenantId, q.from().code(),
                        q.from().interval(), q.to().code(), q.to().interval(), sub.periodEnd());
                return new ScheduleResult(false, sub.periodEnd());
            }
            if (!new BillingSubscriptionWriter(jdbc).scheduleChange(tenantId, sub.id(), q.to(), userId)) {
                throw new PlanChangeException(PlanChangeException.Code.UNAVAILABLE);
            }
            ObjectNode d = planDetails(q);
            d.put("effective_at", sub.periodEnd().toInstant().toString());
            d.put("new_price_minor", q.newPriceMinor());
            if (actor != null) actor.ledger(jdbc, tenantId, sub.id(), "plan_change_scheduled", d);
            else userLedger(tenantId, sub.id(), "plan_change_scheduled", userId, d);
            ObjectNode n = JSON.createObjectNode();
            if (actor != null) n.put("source", "admin");
            n.put("from_plan_code", q.from().code());
            n.put("plan_code", q.to().code());
            n.put("interval", q.to().interval());
            n.put("amount_minor", q.newPriceMinor());
            n.put("effective_at", sub.periodEnd().toInstant().toString());
            notices.queue(tenantId, "downgrade_scheduled", sub.id() + ":" + Instant.now(), sub.mode(), n);
            log.info("plan change scheduled tenant={} {} → {}:{} at {}", tenantId, q.from().code(), q.to().code(),
                    q.to().interval(), sub.periodEnd());
            return new ScheduleResult(true, sub.periodEnd());
        }));
    }

    /** Cancel = Free at the end of the paid period. No charge for the next period; no refund, ever. */
    public ScheduleResult cancel(UUID tenantId, UUID userId) {
        return TenantContext.runAs(tenantId, () -> tx.execute(s -> {
            lockTenant(tenantId);
            Sub sub = loadSub(tenantId, true);
            quoteFor(tenantId, sub, "free", "month", OffsetDateTime.now(ZoneOffset.UTC));   // the same state checks
            return cancelLocked(tenantId, userId, sub, "owner");
        }));
    }

    /**
     * Super admin A5b — cancel at the end of the paid period on the merchant's behalf: {@code cancel_source = 'admin'},
     * ledger actor admin; the owner's notice says when the subscription ends (never "you cancelled"). A dry run of plan
     * changes, or a run already applied, refuses (UNAVAILABLE). No charge, no refund.
     */
    public ScheduleResult cancel(UUID tenantId, BillingActor actor) {
        if (actor == null) throw new IllegalArgumentException("actor");
        return TenantContext.runAs(tenantId, () -> tx.execute(s -> {
            lockTenant(tenantId);
            if (settings.dryRun() || actor.alreadyApplied(jdbc, tenantId)) {
                throw new PlanChangeException(PlanChangeException.Code.UNAVAILABLE);
            }
            Sub sub = loadSub(tenantId, true);
            quoteFor(tenantId, sub, "free", "month", OffsetDateTime.now(ZoneOffset.UTC));   // the same state checks
            if (sub.cancelAtPeriodEnd()) throw new PlanChangeException(PlanChangeException.Code.ALREADY_CANCELLED);
            if (!new BillingSubscriptionWriter(jdbc).scheduleCancel(tenantId, sub.id(), "admin", null)) {
                throw new PlanChangeException(PlanChangeException.Code.UNAVAILABLE);
            }
            ObjectNode d = JSON.createObjectNode();
            d.put("plan_code", sub.plan().code());
            d.put("interval", sub.plan().interval());
            d.put("effective_at", sub.periodEnd().toInstant().toString());
            d.put("source", "admin");
            if (sub.scheduledPlanCode() != null) d.put("replaced_scheduled_plan_code", sub.scheduledPlanCode());
            actor.ledger(jdbc, tenantId, sub.id(), "cancel_scheduled", d);
            ObjectNode n = JSON.createObjectNode();
            n.put("plan_code", sub.plan().code());
            n.put("effective_at", sub.periodEnd().toInstant().toString());
            n.put("source", "admin");
            notices.queue(tenantId, "cancel_scheduled", sub.id() + ":" + Instant.now(), sub.mode(), n);
            log.info("plan cancel scheduled tenant={} at {} source=admin", tenantId, sub.periodEnd());
            return new ScheduleResult(true, sub.periodEnd());
        }));
    }

    /**
     * Super admin A5b — "Undo cancel" on the merchant's behalf: drops a scheduled CANCEL only (never a scheduled plan
     * change), while the paid period hasn't ended. Ledger actor admin; the owner's notice says the subscription
     * continues. Refuses NOTHING_SCHEDULED when there is no cancel, UNAVAILABLE on a plan-changes dry run / repeat.
     */
    public ScheduleResult undoCancel(UUID tenantId, BillingActor actor) {
        if (actor == null) throw new IllegalArgumentException("actor");
        return TenantContext.runAs(tenantId, () -> tx.execute(s -> {
            lockTenant(tenantId);
            if (settings.dryRun() || actor.alreadyApplied(jdbc, tenantId)) {
                throw new PlanChangeException(PlanChangeException.Code.UNAVAILABLE);
            }
            Sub sub = loadSub(tenantId, true);
            if (sub == null || !"active".equals(sub.state()) || !sub.cancelAtPeriodEnd() || sub.periodEnd() == null
                    || !sub.periodEnd().isAfter(OffsetDateTime.now(ZoneOffset.UTC))) {
                throw new PlanChangeException(PlanChangeException.Code.NOTHING_SCHEDULED);
            }
            if (!new BillingSubscriptionWriter(jdbc).clearCancel(tenantId, sub.id())) {
                throw new PlanChangeException(PlanChangeException.Code.NOTHING_SCHEDULED);
            }
            ObjectNode d = JSON.createObjectNode();
            d.put("was", "cancel");
            d.put("plan_code", sub.plan().code());
            d.put("interval", sub.plan().interval());
            actor.ledger(jdbc, tenantId, sub.id(), "scheduled_change_undone", d);
            ObjectNode n = JSON.createObjectNode();
            n.put("plan_code", sub.plan().code());
            n.put("interval", sub.plan().interval());
            n.put("renews_at", sub.periodEnd().toInstant().toString());
            notices.queue(tenantId, "cancel_undone", sub.id() + ":" + actor.adminRunId(), sub.mode(), n);
            log.info("plan cancel undone tenant={} by admin", tenantId);
            return new ScheduleResult(true, sub.periodEnd());
        }));
    }

    private ScheduleResult cancelLocked(UUID tenantId, UUID userId, Sub sub, String source) {
        if (sub.cancelAtPeriodEnd()) throw new PlanChangeException(PlanChangeException.Code.ALREADY_CANCELLED);
        if (settings.dryRun()) {
            log.info("plan change DRY RUN tenant={} would cancel at {} source={}", tenantId, sub.periodEnd(), source);
            return new ScheduleResult(false, sub.periodEnd());
        }
        if (!new BillingSubscriptionWriter(jdbc).scheduleCancel(tenantId, sub.id(), source, userId)) {
            throw new PlanChangeException(PlanChangeException.Code.UNAVAILABLE);
        }
        recordCancel(tenantId, sub, source, userId);
        return new ScheduleResult(true, sub.periodEnd());
    }

    private void recordCancel(UUID tenantId, Sub sub, String source, UUID userId) {
        ObjectNode d = JSON.createObjectNode();
        d.put("plan_code", sub.plan().code());
        d.put("interval", sub.plan().interval());
        d.put("effective_at", sub.periodEnd().toInstant().toString());
        d.put("source", source);
        if (userId != null) userLedger(tenantId, sub.id(), "cancel_scheduled", userId, d);
        else ledger(tenantId, sub.id(), "cancel_scheduled", source, d);
        ObjectNode n = JSON.createObjectNode();
        n.put("plan_code", sub.plan().code());
        n.put("effective_at", sub.periodEnd().toInstant().toString());
        n.put("source", source);
        notices.queue(tenantId, "cancel_scheduled", sub.id() + ":" + Instant.now(), sub.mode(), n);
        log.info("plan cancel scheduled tenant={} at {} source={}", tenantId, sub.periodEnd(), source);
    }

    /** "Undo": drops the scheduled change or cancel; the subscription renews as it was. */
    public ScheduleResult undo(UUID tenantId, UUID userId) {
        return TenantContext.runAs(tenantId, () -> tx.execute(s -> {
            lockTenant(tenantId);
            Sub sub = loadSub(tenantId, true);
            if (sub == null || !"active".equals(sub.state())
                    || (!sub.cancelAtPeriodEnd() && sub.scheduledPlanCode() == null)) {
                throw new PlanChangeException(PlanChangeException.Code.NOTHING_SCHEDULED);
            }
            if (settings.dryRun()) {
                log.info("plan change DRY RUN tenant={} would undo the scheduled change", tenantId);
                return new ScheduleResult(false, sub.periodEnd());
            }
            if (!new BillingSubscriptionWriter(jdbc).clearSchedule(tenantId, sub.id())) {
                throw new PlanChangeException(PlanChangeException.Code.NOTHING_SCHEDULED);
            }
            ObjectNode d = JSON.createObjectNode();
            d.put("was", sub.cancelAtPeriodEnd() ? "cancel" : "plan_change");
            if (sub.scheduledPlanCode() != null) d.put("scheduled_plan_code", sub.scheduledPlanCode());
            userLedger(tenantId, sub.id(), "scheduled_change_undone", userId, d);
            return new ScheduleResult(true, sub.periodEnd());
        }));
    }

    /**
     * Shopify app uninstall (OAuth app only — the caller checks): an {@code active} subscription is cancelled at the end
     * of its paid period, source {@code shopify_uninstall}. In the caller's transaction + tenant context. Returns
     * whether a cancel was recorded (false: no active subscription, already cancelled, or dry run).
     */
    public boolean cancelForUninstall(UUID tenantId) {
        lockTenant(tenantId);
        Sub sub = loadSub(tenantId, true);
        if (sub == null || !"active".equals(sub.state()) || sub.cancelAtPeriodEnd() || sub.periodEnd() == null) return false;
        if (settings.dryRun()) {
            log.info("plan change DRY RUN tenant={} would cancel at {} source=shopify_uninstall", tenantId, sub.periodEnd());
            return false;
        }
        if (!new BillingSubscriptionWriter(jdbc).scheduleCancel(tenantId, sub.id(), "shopify_uninstall", null)) return false;
        recordCancel(tenantId, sub, "shopify_uninstall", null);
        return true;
    }

    // ── helpers ────────────────────────────────────────────────────────────────

    private void lockTenant(UUID tenantId) {
        jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", tenantId + ":billing-checkout");
    }

    private Sub loadSub(UUID tenantId, boolean forUpdate) {
        List<Sub> rows = jdbc.query("""
                SELECT id, state, mode, plan_code, interval, plan_version, current_period_start, current_period_end,
                       cancel_at_period_end, scheduled_plan_code
                  FROM billing_subscriptions WHERE tenant_id = ?""" + (forUpdate ? " FOR UPDATE" : ""),
                (rs, i) -> new Sub(rs.getObject("id", UUID.class), rs.getString("state"), rs.getString("mode"),
                        new Plan(rs.getString("plan_code"), rs.getString("interval"), rs.getInt("plan_version")),
                        rs.getObject("current_period_start", OffsetDateTime.class),
                        rs.getObject("current_period_end", OffsetDateTime.class),
                        rs.getBoolean("cancel_at_period_end"), rs.getString("scheduled_plan_code")), tenantId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** The latest ACTIVE version of (code, interval) — what a new upgrade / schedule moves to. */
    private Plan latest(String code, String interval) {
        List<Integer> v = jdbc.queryForList("SELECT max(version) FROM billing_plans WHERE code = ? AND interval = ? "
                + "AND active", Integer.class, code, interval);
        return v.isEmpty() || v.get(0) == null ? null : new Plan(code, interval, v.get(0));
    }

    private Long price(Plan p) {
        List<Long> rows = jdbc.queryForList("SELECT amount_minor FROM billing_plans WHERE code = ? AND interval = ? "
                + "AND version = ?", Long.class, p.code(), p.interval(), p.version());
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static final String ATTEMPT_COLUMNS = """
            id, tenant_id, status, mode, amount_minor, currency, merchant_order_id, transaction_id, send_started_at,
            payment_method_id, subscription_id, plan_code, interval, plan_version, from_plan_code, from_interval,
            from_plan_version, from_period_end, covers_from, covers_to, kashier_session_id, session_expires_at, created_at
            """;

    private Attempt loadAttempt(UUID attemptId, boolean forUpdate) {
        List<Attempt> rows = jdbc.query("SELECT " + ATTEMPT_COLUMNS + " FROM billing_charge_attempts WHERE id = ? "
                + "AND kind = 'proration'" + (forUpdate ? " FOR UPDATE" : ""), (rs, i) -> new Attempt(
                rs.getObject("id", UUID.class), rs.getObject("tenant_id", UUID.class), rs.getString("status"),
                rs.getString("mode"), rs.getLong("amount_minor"), rs.getString("currency"),
                rs.getString("merchant_order_id"), rs.getString("transaction_id"),
                rs.getObject("send_started_at", OffsetDateTime.class), rs.getObject("payment_method_id", UUID.class),
                rs.getObject("subscription_id", UUID.class),
                new Plan(rs.getString("plan_code"), rs.getString("interval"), rs.getInt("plan_version")),
                new Plan(rs.getString("from_plan_code"), rs.getString("from_interval"), rs.getInt("from_plan_version")),
                rs.getObject("from_period_end", OffsetDateTime.class), rs.getObject("covers_from", OffsetDateTime.class),
                rs.getObject("covers_to", OffsetDateTime.class), rs.getString("kashier_session_id"),
                rs.getObject("session_expires_at", OffsetDateTime.class),
                rs.getObject("created_at", OffsetDateTime.class)), attemptId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private void touch(Attempt a) {
        TenantContext.runAs(a.tenantId(), () -> tx.execute(s -> jdbc.update("UPDATE billing_charge_attempts "
                + "SET reconcile_checks = reconcile_checks + 1, last_checked_at = now() "
                + "WHERE id = ? AND status IN ('pending', 'failed_ambiguous')", a.id())));
    }

    static OffsetDateTime cairoDayStart(Instant now) {
        return now.atZone(BillingPeriods.CAIRO).toLocalDate().atStartOfDay(BillingPeriods.CAIRO).toOffsetDateTime();
    }

    private static OffsetDateTime odt(Object v) {
        if (v instanceof OffsetDateTime o) return o;
        if (v instanceof java.sql.Timestamp t) return t.toInstant().atOffset(ZoneOffset.UTC);
        throw new IllegalStateException("unexpected timestamp type");
    }

    private static String settledBy(String source) {
        return source != null && source.startsWith("ops") ? "ops" : "system";
    }

    private static String safeCode(String s) {
        String c = s.replaceAll("[^A-Za-z0-9_.:-]", "_");
        return c.length() > 100 ? c.substring(0, 100) : c;
    }

    private static ObjectNode planDetails(Quote q) {
        ObjectNode d = JSON.createObjectNode();
        d.put("kind", q.kind().name().toLowerCase(Locale.ROOT));
        d.put("from_plan_code", q.from().code());
        d.put("from_interval", q.from().interval());
        d.put("from_plan_version", q.from().version());
        if (q.to() != null) {
            d.put("plan_code", q.to().code());
            d.put("interval", q.to().interval());
            d.put("plan_version", q.to().version());
        }
        return d;
    }

    private static ObjectNode details(UUID attemptId, String ref, long amountMinor, String mode, String source) {
        ObjectNode d = JSON.createObjectNode();
        d.put("attempt_id", attemptId.toString());
        d.put("merchant_order_id", ref);
        d.put("amount_minor", amountMinor);
        d.put("mode", mode);
        d.put("source", source);
        return d;
    }

    private void ledger(UUID tenantId, UUID subscriptionId, String type, String source, ObjectNode details) {
        String actor = source != null && source.startsWith("ops") ? "ops" : "system";
        jdbc.update("INSERT INTO billing_events (tenant_id, subscription_id, type, actor_type, details) "
                + "VALUES (?, ?, ?, ?, ?::jsonb)", tenantId, subscriptionId, type, actor, details.toString());
    }

    private void userLedger(UUID tenantId, UUID subscriptionId, String type, UUID userId, ObjectNode details) {
        jdbc.update("INSERT INTO billing_events (tenant_id, subscription_id, type, actor_type, actor_id, details) "
                + "VALUES (?, ?, ?, 'user', ?, ?::jsonb)", tenantId, subscriptionId, type, userId, details.toString());
    }
}
