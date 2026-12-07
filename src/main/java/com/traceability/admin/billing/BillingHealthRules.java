package com.traceability.admin.billing;

import com.traceability.admin.platform.HealthRules;
import com.traceability.admin.platform.HealthRules.Evaluation;
import com.traceability.admin.platform.HealthRules.Firing;
import com.traceability.billing.BillingLaunch;
import com.traceability.billing.recovery.BillingDowngrade;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Super admin A5a — billing health: the founder alert rules and the Health page's Billing tile. Pure: per-tenant
 * {@link BillingFacts.Core} (from the snapshot, used only while ≤ 10 min old — older = unknown) in, firings out. Every
 * count is for the RUNNING Kashier mode (BillingFacts). Merchants flagged Test account or Ignore in health are never
 * passed in.
 *
 * <p>Rules (rule_key — scope — fires when):
 * <ul>
 *   <li>{@code billing_webhook_problem} — platform — in the last 24 h a Kashier webhook's read-back came back
 *       mismatch / not_found / ambiguous, or one is still unverified after 30 min; OR no webhook arrived in 24 h while
 *       charges reached Kashier (succeeded / declined). A webhook whose SIGNATURE fails is never stored (S3), so it is
 *       not visible here — only in the app log ({@code kashier webhook rejected}).</li>
 *   <li>{@code billing_charge_stuck} — tenant — a charge attempt started with no outcome: pending > 30 min after it was
 *       sent (renewal / proration) or > 60 min after it was opened (first payment / another card: the hosted page
 *       allows 30 min), failed_ambiguous > 30 min, or any in needs_review.</li>
 *   <li>{@code billing_renewal_not_attempted} — tenant — an active subscription (running mode, not cancelling) has no
 *       renewal attempt for the period that starts at its current period end, {@link #RENEWAL_GRACE} after it was due:
 *       10:00 Cairo on the period end's Cairo date (the daily job; BillingRenewals.DUE_SQL), or the first :20 UTC after
 *       the period end for a scheduled plan change (BillingScheduledChangeJob).</li>
 *   <li>{@code billing_downgrade_overdue} — tenant — a past_due subscription (running mode) still past_due
 *       {@link #DOWNGRADE_GRACE} after {@link BillingDowngrade#downgradeAt} (03:00 Cairo, + the hourly :15 catch-up).
 *       The numbers carry the downgrade job's own hold reason when it logged one.</li>
 *   <li>{@code billing_plan_hold_sync} — tenant — a plan-hold Shopify claim failed_ambiguous, or queued / pending /
 *       failed for more than 1 h (claims of the last 7 days).</li>
 *   <li>{@code billing_notice_failed} — tenant — a billing e-mail (notice — trial reminders 7 / 3 / 1, trial ended,
 *       payment failed, … — or receipt) of the last 3 days failed / unknown, or still unsent after 30 min.</li>
 *   <li>{@code billing_failed_charges_spike} — platform — more than {@link #FAILED_SPIKE_1H} charges declined / failed
 *       in the last hour across all merchants.</li>
 * </ul>
 * A platform rule that isn't firing is unknown while any merchant's billing facts are missing or stale; a tenant's
 * rules are unknown while its own are (never resolved on missing data).
 */
public final class BillingHealthRules {

    private BillingHealthRules() {}

    public static final String WEBHOOK_PROBLEM = "billing_webhook_problem";
    public static final String CHARGE_STUCK = "billing_charge_stuck";
    /**
     * The charge-stuck rule for Change card's 1 EGP card checks (kind 'card_verify'): no outcome 30 min after it was
     * opened / sent, or needs_review. Its own key so the alert row, the e-mail and Health › Billing say "Card check
     * stuck". A card check is never a charge anywhere else (tiles, MRR, failed counts, spike, last charge).
     */
    public static final String CARD_CHECK_STUCK = "billing_card_check_stuck";
    public static final String RENEWAL_NOT_ATTEMPTED = "billing_renewal_not_attempted";
    public static final String DOWNGRADE_OVERDUE = "billing_downgrade_overdue";
    public static final String PLAN_HOLD_SYNC = "billing_plan_hold_sync";
    public static final String NOTICE_FAILED = "billing_notice_failed";
    public static final String FAILED_SPIKE = "billing_failed_charges_spike";

    public static final List<String> PLATFORM_RULES = List.of(WEBHOOK_PROBLEM, FAILED_SPIKE);
    public static final List<String> TENANT_RULES = List.of(CHARGE_STUCK, CARD_CHECK_STUCK, RENEWAL_NOT_ATTEMPTED,
            DOWNGRADE_OVERDUE, PLAN_HOLD_SYNC, NOTICE_FAILED);

    public static final Map<String, String> TITLES = Map.of(
            WEBHOOK_PROBLEM, "Kashier webhooks failing or missing",
            CHARGE_STUCK, "Billing charge stuck",
            CARD_CHECK_STUCK, "Card check stuck",
            RENEWAL_NOT_ATTEMPTED, "Renewal due but not attempted",
            DOWNGRADE_OVERDUE, "Failed payment not moved to Free",
            PLAN_HOLD_SYNC, "Plan-hold Shopify sync failing",
            NOTICE_FAILED, "Billing e-mail not sent",
            FAILED_SPIKE, "Spike of failed charges");

    /** The daily renewal job's local time (BillingRenewalJob, 10:00 Africa/Cairo). */
    public static final LocalTime RENEWAL_AT = LocalTime.of(10, 0);
    /** The hourly scheduled-change job's minute (BillingScheduledChangeJob, :20 UTC). */
    public static final int SCHEDULED_CHANGE_MINUTE = 20;
    public static final Duration RENEWAL_GRACE = Duration.ofHours(2);
    /** After the 03:00 run, the :15 hourly catch-up gets one chance before this fires. */
    public static final Duration DOWNGRADE_GRACE = Duration.ofMinutes(75);
    public static final long FAILED_SPIKE_1H = 3;

    /** One merchant's billing core; null = unknown (no row yet, stale, or its read failed). */
    public record Input(UUID tenantId, String name, BillingFacts.Core core) {}

    /** When the renewal of this subscription's current period is due (null: not renewable — see the class doc). */
    public static Instant renewalDueAt(BillingFacts.Subscription s) {
        if (s == null || s.currentPeriodEnd() == null) return null;
        Instant end = s.currentPeriodEnd();
        if (s.scheduledPlanCode() != null) {
            Instant t = end.truncatedTo(ChronoUnit.HOURS).plus(SCHEDULED_CHANGE_MINUTE, ChronoUnit.MINUTES);
            return t.isBefore(end) ? t.plus(1, ChronoUnit.HOURS) : t;
        }
        return end.atZone(BillingLaunch.CAIRO).toLocalDate().atTime(RENEWAL_AT).atZone(BillingLaunch.CAIRO).toInstant();
    }

    /** Health › Billing's info lines while the renewal job doesn't charge (no alert, no e-mail). */
    public static final String RENEWALS_OFF_INFO = "Renewals off — not charging";
    public static final String RENEWALS_DRY_RUN_INFO = "Renewals in dry run — not charging";

    /**
     * The renewal rule is checked only while the renewal job really charges — billing's own switches through
     * {@link AdminBillingSettings#renewalsCharging} (the {@code BillingRenewalSettings} bean): renewals off
     * ({@code KASHIER_RENEWALS_ENABLED=false}) or in dry run charge nothing by design, so a due period is expected, not
     * a problem. Approved 2026-12-07.
     */
    public static boolean renewalRuleActive(AdminBillingSettings settings) {
        return settings.renewalsCharging();
    }

    /** Info lines for Health › Billing (never an alert). Off wins over dry run. */
    public static List<String> info(AdminBillingSettings settings) {
        if (!settings.renewalsEnabled()) return List.of(RENEWALS_OFF_INFO);
        if (settings.renewalsDryRun()) return List.of(RENEWALS_DRY_RUN_INFO);
        return List.of();
    }

    /** The renewal rule's predicate (also the Subscriptions page's "renewal overdue" flag); false unless charging. */
    public static boolean renewalOverdue(BillingFacts.Core c, AdminBillingSettings settings, Instant now) {
        return renewalRuleActive(settings) && renewalOverdue(c, settings.runningMode(), now);
    }

    static boolean renewalOverdue(BillingFacts.Core c, String runningMode, Instant now) {
        BillingFacts.Subscription s = c.subscription();
        if (s == null || !"active".equals(s.state()) || !runningMode.equals(s.mode()) || s.cancelAtPeriodEnd()) return false;
        Instant due = renewalDueAt(s);
        return due != null && !c.renewalAttempted() && now.isAfter(due.plus(RENEWAL_GRACE));
    }

    /** The downgrade rule's predicate. */
    public static boolean downgradeOverdue(BillingFacts.Core c, String runningMode, Duration minGrace, Instant now) {
        BillingFacts.Subscription s = c.subscription();
        if (s == null || !"past_due".equals(s.state()) || s.pastDueSince() == null || !runningMode.equals(s.mode())) {
            return false;
        }
        return now.isAfter(BillingDowngrade.downgradeAt(s.pastDueSince(), minGrace).plus(DOWNGRADE_GRACE));
    }

    public static Evaluation evaluate(List<Input> tenants, AdminBillingSettings settings, Instant now) {
        String mode = settings.runningMode();
        List<Firing> out = new ArrayList<>();
        List<String> unknownPlatform = new ArrayList<>();
        Set<String> unknownKeys = new LinkedHashSet<>();
        long problems = 0, pendingOld = 0, received = 0, reached = 0, failed1h = 0;
        boolean anyUnknown = false;

        for (Input t : tenants) {
            BillingFacts.Core c = t.core();
            if (c == null) {
                anyUnknown = true;
                for (String r : TENANT_RULES) {
                    // A rule that isn't checked (renewals off / dry run) is never "unknown": its alert simply clears.
                    if (r.equals(RENEWAL_NOT_ATTEMPTED) && !renewalRuleActive(settings)) continue;
                    unknownKeys.add(key(r, t.tenantId()));
                }
                continue;
            }
            problems += c.webhookProblems24h();
            pendingOld += c.webhooksPendingOld();
            received += c.webhooks24h();
            reached += c.reached24h();
            failed1h += c.failed1h();

            if (c.stuck() > 0) {
                out.add(new Firing(CHARGE_STUCK, t.tenantId(), t.name(), TITLES.get(CHARGE_STUCK),
                        numbers("pending", c.stuckPending(), "ambiguous", c.ambiguous(), "needs_review", c.needsReview(),
                                "oldest_minutes", minutes(c.oldestStuckAt(), now), "mode", mode)));
            }
            if (c.cardChecksStuck() > 0) {
                out.add(new Firing(CARD_CHECK_STUCK, t.tenantId(), t.name(), TITLES.get(CARD_CHECK_STUCK),
                        numbers("card_checks", c.cardChecksStuck(), "oldest_minutes", minutes(c.oldestCardCheckAt(), now),
                                "mode", mode)));
            }
            if (renewalOverdue(c, settings, now)) {
                BillingFacts.Subscription s = c.subscription();
                out.add(new Firing(RENEWAL_NOT_ATTEMPTED, t.tenantId(), t.name(), TITLES.get(RENEWAL_NOT_ATTEMPTED),
                        numbers("plan", s.planCode() + " " + s.interval(), "period_end", s.currentPeriodEnd().toString(),
                                "hours_since_due", Duration.between(renewalDueAt(s), now).toHours(),
                                "skip_reason", c.renewalSkipReason(),
                                "renewals", !settings.renewalsEnabled() ? "off" : settings.renewalsDryRun() ? "dry_run" : "on")));
            }
            if (downgradeOverdue(c, mode, settings.downgradeMinGrace(), now)) {
                BillingFacts.Subscription s = c.subscription();
                Instant at = BillingDowngrade.downgradeAt(s.pastDueSince(), settings.downgradeMinGrace());
                out.add(new Firing(DOWNGRADE_OVERDUE, t.tenantId(), t.name(), TITLES.get(DOWNGRADE_OVERDUE),
                        numbers("past_due_since", s.pastDueSince().toString(), "downgrade_at", at.toString(),
                                "hours_late", Duration.between(at, now).toHours(), "held_reason", c.downgradeHeldReason(),
                                "downgrade", !settings.downgradeEnabled() ? "off"
                                        : settings.downgradeDryRun() ? "dry_run" : "on")));
            }
            if (c.planHoldProblems() > 0) {
                out.add(new Firing(PLAN_HOLD_SYNC, t.tenantId(), t.name(), TITLES.get(PLAN_HOLD_SYNC),
                        numbers("claims", c.planHoldProblems())));
            }
            if (c.noticesFailed() + c.receiptsFailed() > 0) {
                out.add(new Firing(NOTICE_FAILED, t.tenantId(), t.name(), TITLES.get(NOTICE_FAILED),
                        numbers("notices", c.noticesFailed(), "kinds", String.join(", ", c.noticeKindsFailed()),
                                "receipts", c.receiptsFailed(), "mode", mode)));
            }
        }

        boolean silent = received == 0 && reached > 0;
        if (problems + pendingOld > 0 || silent) {
            out.add(new Firing(WEBHOOK_PROBLEM, null, null, TITLES.get(WEBHOOK_PROBLEM),
                    numbers("failed_read_back_24h", problems, "unverified_over_30m", pendingOld,
                            "received_24h", received, "charges_reached_kashier_24h", reached, "mode", mode)));
        } else if (anyUnknown) {
            unknownPlatform.add(WEBHOOK_PROBLEM);
        }
        if (failed1h > FAILED_SPIKE_1H) {
            out.add(new Firing(FAILED_SPIKE, null, null, TITLES.get(FAILED_SPIKE),
                    numbers("failed_last_hour", failed1h, "threshold", FAILED_SPIKE_1H, "mode", mode)));
        } else if (anyUnknown) {
            unknownPlatform.add(FAILED_SPIKE);
        }
        return new Evaluation(out, unknownPlatform, List.of(), unknownKeys);
    }

    /** The Health page's Billing tile level: red while any billing rule fires, amber for watch-only signals. */
    public static HealthRules.Level level(Evaluation ev, List<Input> tenants) {
        if (!ev.firings().isEmpty()) return HealthRules.Level.RED;
        boolean anyKnown = tenants.stream().anyMatch(t -> t.core() != null);
        if (!anyKnown && !tenants.isEmpty()) return HealthRules.Level.GREY;
        for (Input t : tenants) {
            BillingFacts.Core c = t.core();
            if (c == null) continue;
            if (c.failed7d() > 0 || c.webhooksPendingOld() > 0) return HealthRules.Level.AMBER;
        }
        return HealthRules.Level.GREEN;
    }

    static Long minutes(Instant at, Instant now) {
        return at == null ? null : Duration.between(at, now).toMinutes();
    }

    /** As FounderAlerts' key — rule + tenant. */
    public static String key(String rule, UUID tenantId) {
        return rule + "|" + (tenantId == null ? new UUID(0, 0) : tenantId);
    }

    static Map<String, Object> numbers(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }
}
