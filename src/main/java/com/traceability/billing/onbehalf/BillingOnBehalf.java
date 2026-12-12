package com.traceability.billing.onbehalf;

import com.traceability.billing.BillingActor;
import com.traceability.billing.BillingLaunch;
import com.traceability.billing.checkout.BillingException;
import com.traceability.billing.kashier.KashierProvider;
import com.traceability.billing.plan.BillingPlanChangeService;
import com.traceability.billing.plan.PlanChangeException;
import com.traceability.billing.plan.PlanChangeRules;
import com.traceability.billing.plan.PlanChangeSettings;
import com.traceability.billing.receipt.BillingReceiptSender;
import com.traceability.billing.recovery.BillingRecoverySettings;
import com.traceability.billing.renewal.BillingComplimentary;
import com.traceability.billing.renewal.BillingRenewalService;
import com.traceability.billing.renewal.BillingRenewalSettings;
import com.traceability.billing.trial.BillingTrialExtensions;
import com.traceability.billing.trial.BillingTrialSettings;
import com.traceability.tenancy.TenantContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Super admin A5b — the billing side of "subscription actions on the merchant's behalf". The admin panel calls ONLY
 * this: one dry run ({@link #preview}) and one apply ({@link #apply}) per action kind. Each delegates to billing's own
 * services (trial extensions, complimentary periods, plan changes, receipts, Pay now) under {@code runAs(tenant)} on
 * app_user with normal RLS — no billing rule is re-implemented here or in admin code.
 *
 * <p>A billing switch that would make an action a no-op (plan changes off / dry run, save card off, renewals off / dry
 * run, Pay now off) is a REFUSAL with its reason, never a silent "done". The running Kashier mode is respected: a
 * subscription of the other mode is refused by the services themselves.
 *
 * <p>The dry run is deterministic for the same state (the admin side hashes it and re-runs it right before executing).
 * It never carries a card, token, Kashier reference, e-mail address or other merchant contact.
 */
@Service
public class BillingOnBehalf {

    /** The kinds, by wire name (the admin panel's ActionKind wires). */
    public static final Set<String> KINDS = Set.of("trial_extend", "trial_extend_undo", "complimentary_month",
            "plan_downgrade", "cancel_at_period_end", "cancel_undo", "receipt_copy", "retry_charge");

    private final JdbcTemplate jdbc;
    private final TransactionTemplate readTx;
    private final KashierProvider kashier;
    private final BillingTrialExtensions trials;
    private final BillingTrialSettings trialSettings;
    private final BillingComplimentary complimentary;
    private final BillingPlanChangeService planChanges;
    private final PlanChangeSettings planSettings;
    private final BillingReceiptSender receipts;
    private final BillingRenewalService renewals;
    private final BillingRenewalSettings renewalSettings;
    private final BillingRecoverySettings recovery;

    public BillingOnBehalf(JdbcTemplate jdbc, PlatformTransactionManager txm, KashierProvider kashier,
                           BillingTrialExtensions trials, BillingTrialSettings trialSettings,
                           BillingComplimentary complimentary, BillingPlanChangeService planChanges,
                           PlanChangeSettings planSettings, BillingReceiptSender receipts, BillingRenewalService renewals,
                           BillingRenewalSettings renewalSettings, BillingRecoverySettings recovery) {
        this.jdbc = jdbc;
        // Not read-only: some of billing's checks lock the subscription row (FOR UPDATE) — the dry run still writes nothing.
        this.readTx = new TransactionTemplate(txm);
        this.kashier = kashier;
        this.trials = trials;
        this.trialSettings = trialSettings;
        this.complimentary = complimentary;
        this.planChanges = planChanges;
        this.planSettings = planSettings;
        this.receipts = receipts;
        this.renewals = renewals;
        this.renewalSettings = renewalSettings;
        this.recovery = recovery;
    }

    // ── dry run ─────────────────────────────────────────────────────────────────────────────────────────────────

    /**
     * The dry run: {@code tenant} {name}, {@code runningMode}, {@code before} (the subscription now), and either
     * {@code after} + {@code emails} (what will change, who is e-mailed) or {@code refusal} {code, message}.
     * {@code found} false when the tenant isn't visible.
     */
    public Map<String, Object> preview(String kind, UUID tenantId, Map<String, Object> params) {
        requireKind(kind);
        return TenantContext.runAs(tenantId, () -> readTx.execute(s -> {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("kind", kind);
            List<String> name = jdbc.queryForList("SELECT name FROM tenants WHERE id = ?", String.class, tenantId);
            if (name.isEmpty()) {
                out.put("found", false);
                return out;
            }
            out.put("found", true);
            Map<String, Object> tenant = new LinkedHashMap<>();
            tenant.put("name", name.get(0));
            out.put("tenant", tenant);
            out.put("runningMode", mode());
            out.put("params", params == null ? Map.of() : new LinkedHashMap<>(params));
            out.put("before", summary(tenantId));
            try {
                Plan p = plan(kind, tenantId, params);
                out.put("after", p.after());
                out.put("emails", p.emails());
                if (!p.notes().isEmpty()) out.put("notes", p.notes());
            } catch (OnBehalfRefused r) {
                Map<String, Object> ref = new LinkedHashMap<>();
                ref.put("code", r.code());
                ref.put("message", r.getMessage());
                out.put("refusal", ref);
            }
            return out;
        }));
    }

    private record Plan(Map<String, Object> after, List<Map<String, Object>> emails, List<String> notes) {}

    /** Caller: runAs + read transaction. */
    private Plan plan(String kind, UUID tenantId, Map<String, Object> params) {
        Map<String, Object> after = new LinkedHashMap<>();
        List<Map<String, Object>> emails = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        switch (kind) {
            case "trial_extend", "trial_extend_undo" -> {
                BillingTrialExtensions.Change c = "trial_extend".equals(kind)
                        ? trials.planExtend(tenantId, intParam(params, "days"))
                        : trials.planUndo(tenantId);
                after.put("trialEndsAt", c.toEnd().toString());
                after.put("trialLastDay", lastDay(c.toEnd()));
                after.put("trialExtensionDays", c.daysAfter());
                emails.add(email("trial_extended", trialSettings.noticesEnabled(),
                        "TRACED_BILLING_TRIAL_NOTICES_ENABLED"));
            }
            case "complimentary_month" -> {
                BillingComplimentary.Grant g = complimentary.plan(tenantId, requireMode());
                after.put("complimentaryPeriodStart", g.periodStart().toInstant().toString());
                after.put("complimentaryPeriodEnd", g.periodEnd().toInstant().toString());
                after.put("planCode", g.planCode());
                after.put("nextChargeAt", g.periodEnd().toInstant().toString());
                after.put("amountMinor", 0);
                emails.add(email("complimentary_period", recovery.noticesEnabled(), "TRACED_BILLING_NOTICES_ENABLED"));
                notes.add(renewalSettings.enabled() && !renewalSettings.dryRun()
                        ? "Applied by the renewal job on " + g.periodStart().toInstant() + " (nothing charged)."
                        : "Renewals are " + (renewalSettings.enabled() ? "in dry run" : "off")
                          + " — the free month is recorded now and applied when renewals run.");
            }
            case "plan_downgrade" -> {
                requirePlanChanges();
                String planCode = strParam(params, "planCode");
                String interval = strParam(params, "interval");
                if ("free".equals(planCode)) {
                    throw new OnBehalfRefused("USE_CANCEL", "Moving to Free is a cancel — use Cancel at period end.");
                }
                BillingPlanChangeService.Quote q = quote(tenantId, planCode, interval);
                if (q.kind() != PlanChangeRules.Kind.SCHEDULED) {
                    throw new OnBehalfRefused("UPGRADES_NOT_ALLOWED",
                            "Only a downgrade at the period end can be scheduled here (no upgrades).");
                }
                after.put("scheduledPlanCode", q.to().code());
                after.put("scheduledInterval", q.to().interval());
                after.put("scheduledPlanVersion", q.to().version());
                after.put("renewalPriceMinor", q.newPriceMinor());
                after.put("effectiveAt", q.renewsAt().toInstant().toString());
                if (Boolean.TRUE.equals(summary(tenantId).get("cancelAtPeriodEnd"))) {
                    notes.add("This replaces the scheduled cancel.");
                }
                emails.add(email("downgrade_scheduled", recovery.noticesEnabled(), "TRACED_BILLING_NOTICES_ENABLED"));
            }
            case "cancel_at_period_end" -> {
                requirePlanChanges();
                quote(tenantId, "free", "month");
                Map<String, Object> now = summary(tenantId);
                if (Boolean.TRUE.equals(now.get("cancelAtPeriodEnd"))) {
                    throw new OnBehalfRefused("ALREADY_CANCELLED", "A cancel is already scheduled.");
                }
                if (now.get("scheduledPlanCode") != null) notes.add("This replaces the scheduled plan change.");
                after.put("cancelAtPeriodEnd", true);
                after.put("cancelSource", "admin");
                after.put("movesToFreeAt", now.get("currentPeriodEnd"));
                emails.add(email("cancel_scheduled", recovery.noticesEnabled(), "TRACED_BILLING_NOTICES_ENABLED"));
            }
            case "cancel_undo" -> {
                requirePlanChanges();
                Map<String, Object> now = summary(tenantId);
                if (!"active".equals(now.get("state")) || !Boolean.TRUE.equals(now.get("cancelAtPeriodEnd"))) {
                    throw new OnBehalfRefused("NOTHING_TO_UNDO", "No cancel is scheduled.");
                }
                Object end = now.get("currentPeriodEnd");
                if (end == null || !Instant.parse((String) end).isAfter(Instant.now())) {
                    throw new OnBehalfRefused("PERIOD_ENDED", "The paid period already ended.");
                }
                after.put("cancelAtPeriodEnd", false);
                after.put("renewsAt", end);
                emails.add(email("cancel_undone", recovery.noticesEnabled(), "TRACED_BILLING_NOTICES_ENABLED"));
            }
            case "receipt_copy" -> {
                UUID receiptId = uuidParam(params, "receiptId");
                BillingReceiptSender.CopyCheck c = receipts.copyCheck(tenantId, receiptId)
                        .orElseThrow(() -> new OnBehalfRefused("RECEIPT_NOT_FOUND", "No such receipt for this merchant."));
                if (!c.hasOwner()) throw new OnBehalfRefused("NO_OWNER", "The store has no active owner to e-mail.");
                after.put("receiptNumber", c.receiptNumber());
                after.put("receiptKind", c.kind());
                after.put("receiptMode", c.mode());
                after.put("amountMinor", c.amountMinor());
                Map<String, Object> e = new LinkedHashMap<>();
                e.put("to", "store owner (oldest active)");
                e.put("what", "Copy of receipt " + c.receiptNumber());
                e.put("sent", true);
                emails.add(e);
            }
            case "retry_charge" -> {
                if (!kashier.available()) throw new OnBehalfRefused("KASHIER_UNAVAILABLE", "Kashier isn't set up.");
                if (!kashier.config().saveCardEnabled()) {
                    throw new OnBehalfRefused("SAVE_CARD_OFF", "Saved cards are off (KASHIER_SAVE_CARD_ENABLED=false) — "
                            + "there is no card to charge.");
                }
                if (!renewalSettings.enabled()) {
                    throw new OnBehalfRefused("RENEWALS_OFF", "Renewals aren't charging (KASHIER_RENEWALS_ENABLED off).");
                }
                if (renewalSettings.dryRun()) {
                    throw new OnBehalfRefused("RENEWALS_DRY_RUN",
                            "Renewals are in dry run (TRACED_BILLING_RENEWALS_DRY_RUN) — nothing would be charged.");
                }
                if (!recovery.payNowEnabled()) {
                    throw new OnBehalfRefused("PAY_NOW_OFF", "Pay now is switched off (TRACED_BILLING_PAY_NOW_ENABLED).");
                }
                BillingRenewalService.PayNowCheck c;
                try {
                    c = renewals.payNowCheck(tenantId);
                } catch (BillingException e) {
                    throw refused(e);
                }
                after.put("chargeAmountMinor", c.amountMinor());
                after.put("planCode", c.planCode());
                after.put("interval", c.interval());
                after.put("periodStart", iso(c.periodStart()));
                after.put("periodEnd", iso(c.periodEnd()));
                after.put("triesToday", c.triesToday());
                after.put("dailyCap", c.dailyCap());
                after.put("onSuccess", "active again on the same renewal day; a receipt is e-mailed");
                Map<String, Object> e = new LinkedHashMap<>();
                e.put("to", "store owner (oldest active)");
                e.put("what", "payment receipt, only if the charge succeeds");
                e.put("sent", true);
                emails.add(e);
            }
            default -> throw new IllegalArgumentException("kind");
        }
        return new Plan(after, emails, notes);
    }

    // ── apply ───────────────────────────────────────────────────────────────────────────────────────────────────

    /**
     * Applies the action as {@code actor} (each service in its own transaction, idempotent on the actor's run id).
     * Returns {@code before}, {@code after} (the subscription re-read) and {@code outcome}. A refusal (the state
     * changed, a switch, a repeat) → {@link OnBehalfRefused} with nothing written.
     */
    public Map<String, Object> apply(String kind, UUID tenantId, Map<String, Object> params, BillingActor actor) {
        requireKind(kind);
        if (actor == null) throw new IllegalArgumentException("actor");
        Map<String, Object> before = TenantContext.runAs(tenantId, () -> readTx.execute(s -> summary(tenantId)));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("before", before);
        String outcome;
        try {
            switch (kind) {
                case "trial_extend" -> {
                    trials.extend(tenantId, intParam(params, "days"), actor, modeOrLive());
                    outcome = "trial_extended";
                }
                case "trial_extend_undo" -> {
                    trials.undo(tenantId, actor, modeOrLive());
                    outcome = "trial_extension_undone";
                }
                case "complimentary_month" -> {
                    complimentary.grant(tenantId, actor, requireMode());
                    outcome = "complimentary_period_granted";
                }
                case "plan_downgrade" -> {
                    requirePlanChanges();
                    String planCode = strParam(params, "planCode");
                    String interval = strParam(params, "interval");
                    BillingPlanChangeService.Quote q = quote(tenantId, planCode, interval);
                    if (q.kind() != PlanChangeRules.Kind.SCHEDULED) {
                        throw new OnBehalfRefused("UPGRADES_NOT_ALLOWED", "Only a downgrade can be scheduled here.");
                    }
                    planChanges.schedule(tenantId, actor, planCode, interval);
                    outcome = "plan_change_scheduled";
                }
                case "cancel_at_period_end" -> {
                    requirePlanChanges();
                    planChanges.cancel(tenantId, actor);
                    outcome = "cancel_scheduled";
                }
                case "cancel_undo" -> {
                    requirePlanChanges();
                    planChanges.undoCancel(tenantId, actor);
                    outcome = "cancel_undone";
                }
                case "receipt_copy" -> {
                    BillingReceiptSender.CopyOutcome o;
                    try {
                        o = receipts.sendCopy(tenantId, uuidParam(params, "receiptId"), actor);
                    } catch (IllegalStateException e) {
                        throw new OnBehalfRefused("RECEIPT_" + e.getMessage().toUpperCase(Locale.ROOT),
                                "The receipt copy couldn't be sent (" + e.getMessage() + ").");
                    }
                    outcome = o == BillingReceiptSender.CopyOutcome.SENT ? "receipt_copy_sent" : "receipt_copy_failed";
                }
                case "retry_charge" -> {
                    TenantContext.runAs(tenantId, () -> readTx.execute(s -> plan(kind, tenantId, params)));  // switches
                    BillingRenewalService.Outcome o = renewals.payNow(tenantId, actor);
                    outcome = "charge_" + o.name().toLowerCase(Locale.ROOT);
                }
                default -> throw new IllegalArgumentException("kind");
            }
        } catch (PlanChangeException e) {
            throw refused(e);
        } catch (BillingException e) {
            throw refused(e);
        }
        out.put("after", TenantContext.runAs(tenantId, () -> readTx.execute(s -> summary(tenantId))));
        out.put("outcome", outcome);
        return out;
    }

    /** True when a billing ledger row of this admin run exists (the sweep's answer to "did it apply?"). */
    public boolean applied(UUID tenantId, UUID runId) {
        return Boolean.TRUE.equals(TenantContext.runAs(tenantId, () -> readTx.execute(s ->
                BillingActor.alreadyApplied(jdbc, tenantId, runId))));
    }

    // ── the subscription summary (before / after) ─────────────────────────────────────────────────────────────────

    /** Plan, state, dates and flags — never a card, token, reference or contact. Caller: runAs + transaction. */
    Map<String, Object> summary(UUID tenantId) {
        Map<String, Object> m = new LinkedHashMap<>();
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT state, mode, plan_code, interval, plan_version, current_period_start, current_period_end,
                       trial_ends_at, trial_extension_days, cancel_at_period_end, cancel_source,
                       scheduled_plan_code, scheduled_interval
                  FROM billing_subscriptions WHERE tenant_id = ?""", tenantId);
        if (rows.isEmpty()) {
            m.put("state", "none");
            return m;
        }
        Map<String, Object> r = rows.get(0);
        m.put("state", r.get("state"));
        m.put("mode", r.get("mode"));
        m.put("planCode", r.get("plan_code"));
        m.put("interval", r.get("interval"));
        m.put("planVersion", r.get("plan_version"));
        m.put("currentPeriodStart", iso(r.get("current_period_start")));
        m.put("currentPeriodEnd", iso(r.get("current_period_end")));
        m.put("trialEndsAt", iso(r.get("trial_ends_at")));
        m.put("trialExtensionDays", r.get("trial_extension_days"));
        m.put("cancelAtPeriodEnd", r.get("cancel_at_period_end"));
        m.put("cancelSource", r.get("cancel_source"));
        m.put("scheduledPlanCode", r.get("scheduled_plan_code"));
        m.put("scheduledInterval", r.get("scheduled_interval"));
        List<String> next = r.get("current_period_end") == null ? List.of() : jdbc.queryForList(
                "SELECT status FROM billing_periods WHERE tenant_id = ? AND period_start = ?", String.class, tenantId,
                r.get("current_period_end"));
        m.put("nextPeriodStatus", next.isEmpty() ? null : next.get(0));
        return m;
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────────────────

    private BillingPlanChangeService.Quote quote(UUID tenantId, String planCode, String interval) {
        try {
            return planChanges.quote(tenantId, planCode, interval);
        } catch (PlanChangeException e) {
            throw refused(e);
        }
    }

    private void requirePlanChanges() {
        if (!planSettings.enabled()) {
            throw new OnBehalfRefused("PLAN_CHANGES_OFF", "Plan changes are off (TRACED_BILLING_PLAN_CHANGES_ENABLED).");
        }
        if (planSettings.dryRun()) {
            throw new OnBehalfRefused("PLAN_CHANGES_DRY_RUN",
                    "Plan changes are in dry run (TRACED_BILLING_PLAN_CHANGES_DRY_RUN) — nothing would change.");
        }
    }

    private String mode() {
        return kashier.available() ? kashier.config().mode().name().toLowerCase(Locale.ROOT) : null;
    }

    private String requireMode() {
        String m = mode();
        if (m == null) throw new OnBehalfRefused("KASHIER_UNAVAILABLE", "Kashier isn't set up on this server.");
        return m;
    }

    private String modeOrLive() {
        String m = mode();
        return m == null ? "live" : m;
    }

    private static OnBehalfRefused refused(PlanChangeException e) {
        return new OnBehalfRefused(e.code().name(), e.getMessage());
    }

    private static OnBehalfRefused refused(BillingException e) {
        return new OnBehalfRefused(e.code().name(), e.getMessage());
    }

    private static Map<String, Object> email(String notice, boolean on, String switchName) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("to", "every active store owner");
        e.put("notice", notice);
        e.put("sent", on);
        if (!on) e.put("why", switchName + " is off — no e-mail");
        return e;
    }

    private static void requireKind(String kind) {
        if (!KINDS.contains(kind)) throw new IllegalArgumentException("unknown billing action kind");
    }

    private static int intParam(Map<String, Object> p, String key) {
        Object v = p == null ? null : p.get(key);
        if (v instanceof Number n && n.doubleValue() == Math.rint(n.doubleValue())) return n.intValue();
        throw new OnBehalfRefused("BAD_PARAMS", "Missing or invalid " + key + ".");
    }

    private static String strParam(Map<String, Object> p, String key) {
        Object v = p == null ? null : p.get(key);
        if (v instanceof String s && !s.isBlank() && s.length() <= 20) return s;
        throw new OnBehalfRefused("BAD_PARAMS", "Missing or invalid " + key + ".");
    }

    private static UUID uuidParam(Map<String, Object> p, String key) {
        Object v = p == null ? null : p.get(key);
        try {
            if (v instanceof String s) return UUID.fromString(s);
        } catch (IllegalArgumentException ignored) {
            // fall through
        }
        throw new OnBehalfRefused("BAD_PARAMS", "Missing or invalid " + key + ".");
    }

    private static String lastDay(Instant end) {
        return end.atZone(BillingLaunch.CAIRO).toLocalDate().minusDays(1).toString();
    }

    private static String iso(Object v) {
        if (v == null) return null;
        if (v instanceof OffsetDateTime o) return o.toInstant().toString();
        if (v instanceof java.sql.Timestamp t) return t.toInstant().toString();
        if (v instanceof Instant i) return i.toString();
        return v.toString();
    }
}
