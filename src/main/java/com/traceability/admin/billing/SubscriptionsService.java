package com.traceability.admin.billing;

import com.traceability.admin.AdminAudit;
import com.traceability.admin.AdminException;
import com.traceability.admin.AdminLoginService.Client;
import com.traceability.admin.AdminPrincipal;
import com.traceability.admin.merchants.AdminTenantFlags;
import com.traceability.admin.platform.AdminTenantLoop;
import com.traceability.admin.platform.AdminTimings;
import com.traceability.admin.snapshot.TenantSnapshots;
import com.traceability.billing.BillingLaunch;
import com.traceability.billing.entitlements.Entitlements;
import com.traceability.tenancy.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Super admin A5a — the Subscriptions page (READ-ONLY). Everything per merchant comes from the background snapshot
 * ({@link TenantSnapshots}, one SELECT on the admin pool): {@code billing} (read every run) and {@code billingUsage}
 * (at the tier's cadence) — no tenant is read on page load. The Merchant 360 Billing tab ({@link #merchantBilling}) is
 * a live read of ONE tenant under {@code TenantContext.runAs} on app_user + RLS (the A2b record-view pattern).
 *
 * <p>Definitions (one place — {@link #summarize}, pure):
 * <ul>
 *   <li><b>Plan</b> — the subscription's plan (a trial is Max); no subscription row = "none".</li>
 *   <li><b>Status</b> — trialing / active / past_due / free (a Free row: {@code failed_to_free} when it got there by
 *       a failed payment — downgraded_at set, no cancel source; {@code cancelled} when a cancel ended it); plus the
 *       flags {@code cancelling} (cancel at period end), {@code planHeld} (pieces held by the plan).</li>
 *   <li><b>MRR</b> — active subscriptions in LIVE mode of merchants not flagged Test account: a monthly plan's price +
 *       a yearly plan's price / 12, the subscription's OWN plan version, VAT-inclusive as stored; trial / free / past
 *       due = 0. Test-mode MRR is shown apart. Whole piastres (the yearly / 12 is floored per subscription).</li>
 *   <li><b>Paid this month</b> — succeeded charges (first / renewal / recovery / proration) settled since the 1st of
 *       this Cairo month, live mode; a snapshot from an earlier month counts 0.</li>
 *   <li><b>Failed charges (7 days)</b> — declined / failed attempts of the RUNNING Kashier mode.</li>
 *   <li><b>Trials ending (7 days)</b> — trialing with trial_ends_at within the next 7 days.</li>
 *   <li><b>Paid start (7 days)</b> — {@link BillingLaunch#paidStartDate} of the signup is today … today + 7 (Cairo),
 *       merchants billing applies to (not exempt — demo / review); <b>billing day</b> — that date is
 *       {@link BillingLaunch#PAID_PLANS_START}.</li>
 * </ul>
 * Merchants flagged Test account are listed (marked) but left out of every tile.
 */
@Service
public class SubscriptionsService {

    private static final Logger log = LoggerFactory.getLogger(SubscriptionsService.class);

    public static final List<String> PLANS = List.of("free", "plus", "pro", "max", "none");
    public static final List<String> STATUSES = List.of("trialing", "active", "past_due", "failed_to_free", "cancelled",
            "free", "none");

    private final AdminTenantLoop loop;
    private final AdminTenantFlags flags;
    private final TenantSnapshots snapshots;
    private final AdminAudit audit;
    private final AdminBillingSettings settings;
    private final BillingFacts facts;

    public SubscriptionsService(AdminTenantLoop loop, AdminTenantFlags flags, TenantSnapshots snapshots,
                                AdminAudit audit, AdminBillingSettings settings, BillingFacts facts) {
        this.loop = loop;
        this.flags = flags;
        this.snapshots = snapshots;
        this.audit = audit;
        this.settings = settings;
        this.facts = facts;
    }

    /** One merchant as the page sees it (snapshot sections may be null: not computed yet / read failed). */
    public record Entry(UUID tenantId, String name, Instant createdAt, boolean flaggedTest, Instant computedAt,
                        BillingFacts.Core core, BillingFacts.Usage usage) {}

    // ── the page ─────────────────────────────────────────────────────────────────────────────────────────────────

    public Map<String, Object> page(AdminPrincipal p, Client client) {
        long t0 = System.nanoTime();
        try {
            Instant now = Instant.now();
            Map<UUID, AdminTenantFlags.Flags> f = flags.all();
            Map<UUID, TenantSnapshots.Row> rows = AdminTimings.time("subscriptions.snapshot", snapshots::all);
            List<Entry> entries = new ArrayList<>();
            for (AdminTenantLoop.Tenant t : loop.tenants()) {
                TenantSnapshots.Row r = rows.get(t.id());
                AdminTenantFlags.Flags fl = f.get(t.id());
                entries.add(new Entry(t.id(), t.name(), t.createdAt(), fl != null && fl.isTest(),
                        r == null ? null : r.computedAt(), r == null ? null : r.billing(),
                        r == null ? null : r.billingUsage()));
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("asOf", now.toString());
            out.put("switches", settings.describe());
            out.put("billingDay", BillingLaunch.PAID_PLANS_START.toString());
            out.put("summary", summarize(entries, now));
            List<Map<String, Object>> list = new ArrayList<>();
            for (Entry e : entries) list.add(row(e, settings, now));
            out.put("merchants", list);

            Map<String, Object> d = new LinkedHashMap<>();
            d.put("view", "subscriptions");
            d.put("merchants", list.size());
            audit.record(p.adminUserId(), "subscriptions_view", client.ip(), client.userAgent(), d);
            return out;
        } finally {
            log.info("admin endpoint timing view=subscriptions ms={}", AdminTimings.ms(t0));
        }
    }

    /** The Merchant 360 Billing tab — ONE tenant, live, read-only. Audited {@code merchant_billing_view} (tenant id). */
    public Map<String, Object> merchantBilling(AdminPrincipal p, UUID tenantId, Client client) {
        long t0 = System.nanoTime();
        try {
            AdminTenantLoop.Tenant t = loop.tenants().stream().filter(x -> x.id().equals(tenantId)).findFirst()
                    .orElse(null);
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("view", "merchant_billing");
            d.put("tenant_id", tenantId.toString());
            d.put("found", t != null);
            audit.record(p.adminUserId(), "merchant_billing_view", client.ip(), client.userAgent(), d);
            if (t == null) throw AdminException.notFound();
            Map<String, Object> out = new LinkedHashMap<>(TenantContext.runAs(tenantId, () -> facts.detail(tenantId)));
            out.put("tenantId", tenantId.toString());
            out.put("paidStartDate", BillingLaunch.paidStartDate(t.createdAt()).toString());
            out.put("switches", settings.describe());
            return out;
        } finally {
            log.info("admin endpoint timing view=merchant_billing ms={}", AdminTimings.ms(t0));
        }
    }

    // ── pure: one row, the tiles ─────────────────────────────────────────────────────────────────────────────────

    /** The plan bucket: the subscription's plan code, "none" without a row. */
    static String plan(BillingFacts.Subscription s) {
        return s == null || s.planCode() == null ? "none" : s.planCode();
    }

    static String status(BillingFacts.Subscription s) {
        if (s == null) return "none";
        if ("free".equals(s.state())) {
            if (s.cancelSource() != null) return "cancelled";
            if (s.downgradedAt() != null) return "failed_to_free";
            return "free";
        }
        return s.state();
    }

    /** Monthly recurring revenue of one subscription in piastres (0 unless active with a known price). */
    public static long mrrMinor(BillingFacts.Subscription s) {
        if (s == null || !"active".equals(s.state()) || s.amountMinor() == null) return 0;
        if ("year".equals(s.interval())) return s.amountMinor() / 12;
        if ("month".equals(s.interval())) return s.amountMinor();
        return 0;
    }

    static Map<String, Object> row(Entry e, AdminBillingSettings settings, Instant now) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("tenantId", e.tenantId().toString());
        m.put("name", e.name());
        if (e.flaggedTest()) m.put("test", true);
        if (e.createdAt() != null) m.put("paidStartDate", BillingLaunch.paidStartDate(e.createdAt()).toString());
        if (e.computedAt() == null) {
            m.put("computing", true);
        }
        BillingFacts.Core c = e.core();
        if (c != null) {
            m.put("factsAt", c.at().toString());
            BillingFacts.Subscription s = c.subscription();
            m.put("plan", plan(s));
            m.put("status", status(s));
            if (s != null) {
                m.put("interval", s.interval());
                if (s.mode() != null) m.put("mode", s.mode());
                if (s.amountMinor() != null) m.put("amountMinor", s.amountMinor());
                if (s.currentPeriodEnd() != null) m.put("currentPeriodEnd", s.currentPeriodEnd().toString());
                if ("active".equals(s.state()) && !s.cancelAtPeriodEnd() && s.currentPeriodEnd() != null) {
                    m.put("nextRenewal", s.currentPeriodEnd().toString());
                    if (BillingHealthRules.renewalOverdue(c, settings, now)) m.put("renewalOverdue", true);
                }
                if (s.trialEndsAt() != null) m.put("trialEndsAt", s.trialEndsAt().toString());
                if (s.cancelAtPeriodEnd()) m.put("cancelling", true);
                if (s.scheduledPlanCode() != null) {
                    m.put("scheduledChange", s.scheduledPlanCode() + " " + s.scheduledInterval());
                }
                if (s.pastDueSince() != null) m.put("pastDueSince", s.pastDueSince().toString());
            }
            if (c.lastCharge() != null) {
                BillingFacts.LastCharge lc = c.lastCharge();
                Map<String, Object> l = new LinkedHashMap<>();
                l.put("kind", lc.kind());
                l.put("status", lc.status());
                l.put("mode", lc.mode());
                l.put("amountMinor", lc.amountMinor());
                if (lc.at() != null) l.put("at", lc.at().toString());
                if (lc.code() != null) l.put("code", lc.code());
                m.put("lastCharge", l);
            }
            m.put("cardOnFile", c.card() != null);
            if (c.card() != null) {
                Map<String, Object> card = new LinkedHashMap<>();
                if (c.card().brand() != null) card.put("brand", c.card().brand());
                if (c.card().last4() != null) card.put("last4", c.card().last4());
                card.put("mode", c.card().mode());
                m.put("card", card);
            }
            if (c.stuck() > 0) m.put("chargeStuck", true);
        }
        BillingFacts.Usage u = e.usage();
        if (u != null) {
            m.put("effectivePlan", u.effectivePlan());
            m.put("planSource", u.source());
            m.put("billingOn", u.billingOn());
            m.put("usage", Map.of(
                    "pieces", usage(u.pieces(), u.piecesLimit()),
                    "users", usage(u.users(), u.usersLimit()),
                    "locations", usage(u.locations(), u.locationsLimit())));
            if (u.planHeldPieces() > 0) {
                m.put("planHeld", true);
                m.put("planHeldPieces", u.planHeldPieces());
            }
            if (u.overLimit()) m.put("overLimit", true);
            if (u.receivingStopped()) m.put("receivingStopped", true);
        }
        return m;
    }

    private static Map<String, Object> usage(long used, Integer limit) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("used", used);
        if (limit != null) m.put("limit", limit);
        return m;
    }

    /** The tiles. Test-flagged merchants are left out of every number. */
    public static Map<String, Object> summarize(List<Entry> entries, Instant now) {
        Map<String, Long> byPlan = new LinkedHashMap<>();
        for (String p : PLANS) byPlan.put(p, 0L);
        Map<String, Long> byStatus = new LinkedHashMap<>();
        for (String s : STATUSES) byStatus.put(s, 0L);
        long cancelling = 0, planHeld = 0, mrrLive = 0, mrrTest = 0, paidLive = 0, paidTest = 0, failed7d = 0;
        long trialsEnding = 0, paidStartSoon = 0, billingDay = 0, computing = 0, test = 0;
        String month = now.atZone(BillingLaunch.CAIRO).toLocalDate().toString().substring(0, 7);
        LocalDate today = now.atZone(BillingLaunch.CAIRO).toLocalDate();
        Map<String, Long> paidByDate = new TreeMap<>();
        for (Entry e : entries) {
            if (e.flaggedTest()) {
                test++;
                continue;
            }
            BillingFacts.Core c = e.core();
            BillingFacts.Usage u = e.usage();
            boolean exempt = u != null && Entitlements.SOURCE_EXEMPT.equals(u.source());
            if (c == null) {
                computing++;
            } else {
                BillingFacts.Subscription s = c.subscription();
                byPlan.merge(plan(s), 1L, Long::sum);
                byStatus.merge(status(s), 1L, Long::sum);
                if (s != null && s.cancelAtPeriodEnd()) cancelling++;
                if (s != null && "live".equals(s.mode())) mrrLive += mrrMinor(s);
                else if (s != null && "test".equals(s.mode())) mrrTest += mrrMinor(s);
                if (month.equals(c.paidMonth())) {
                    paidLive += c.paidMonthLiveMinor();
                    paidTest += c.paidMonthTestMinor();
                }
                failed7d += c.failed7d();
                if (s != null && "trialing".equals(s.state()) && s.trialEndsAt() != null
                        && !s.trialEndsAt().isBefore(now) && s.trialEndsAt().isBefore(now.plusSeconds(7 * 86400))) {
                    trialsEnding++;
                }
            }
            if (u != null && u.planHeldPieces() > 0) planHeld++;
            if (!exempt && e.createdAt() != null) {
                LocalDate start = BillingLaunch.paidStartDate(e.createdAt());
                if (!start.isBefore(today) && !start.isAfter(today.plusDays(7))) paidStartSoon++;
                if (start.equals(BillingLaunch.PAID_PLANS_START)) billingDay++;
                if (!start.isBefore(today)) paidByDate.merge(start.toString(), 1L, Long::sum);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("byPlan", byPlan);
        out.put("byStatus", byStatus);
        out.put("cancelling", cancelling);
        out.put("planHeld", planHeld);
        out.put("mrrMinor", mrrLive);
        out.put("mrrTestMinor", mrrTest);
        out.put("paidThisMonthMinor", paidLive);
        out.put("paidThisMonthTestMinor", paidTest);
        out.put("failedCharges7d", failed7d);
        out.put("trialsEnding7d", trialsEnding);
        out.put("paidStartNext7d", paidStartSoon);
        out.put("billingDayMerchants", billingDay);
        out.put("upcomingPaidStarts", paidByDate);
        out.put("computing", computing);
        out.put("testFlagged", test);
        return out;
    }
}
