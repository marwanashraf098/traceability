package com.traceability.billing.trial;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.traceability.billing.BillingActor;
import com.traceability.billing.BillingLaunch;
import com.traceability.billing.BillingRollout;
import com.traceability.billing.BillingSubscriptionWriter;
import com.traceability.billing.onbehalf.OnBehalfRefused;
import com.traceability.billing.recovery.BillingNotices;
import com.traceability.tenancy.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Super admin A5b — "Extend trial by N days" and "Undo last extension". The trial end stays ONE function:
 * {@link BillingLaunch#trialEndsAt} of the tenant's signup PLUS the extension days stored on its subscription
 * ({@code trial_extension_days}, ≤ {@link BillingLaunch#MAX_TRIAL_EXTENSION_DAYS} in total). This class only moves the
 * stored days and writes the column every reader already reads ({@code trial_ends_at}) through
 * {@link BillingSubscriptionWriter#setTrialExtension}. Only a running trial (trialing, end still ahead, trials on, a
 * billed merchant); never restarts an ended trial and never moves an end into the past.
 */
@Component
public class BillingTrialExtensions {

    private static final Logger log = LoggerFactory.getLogger(BillingTrialExtensions.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final BillingTrialSettings settings;
    private final BillingNotices notices;

    public BillingTrialExtensions(JdbcTemplate jdbc, PlatformTransactionManager txm, BillingTrialSettings settings,
                                  BillingNotices notices) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txm);
        this.settings = settings;
        this.notices = notices;
    }

    /** A planned change of the trial end (the dry run, and what an apply writes). */
    public record Change(UUID subscriptionId, Instant fromEnd, Instant toEnd, int daysBefore, int daysAfter,
                         Integer lastAfter, int changeDays) {}

    /** Dry run of an extension by {@code days} (caller's transaction + tenant context). */
    public Change planExtend(UUID tenantId, int days) {
        if (days < 1 || days > BillingLaunch.MAX_TRIAL_EXTENSION_DAYS) {
            throw new OnBehalfRefused("BAD_DAYS", "Choose 1 to 30 days.");
        }
        Row r = running(tenantId);
        int after = r.days() + days;
        if (after > BillingLaunch.MAX_TRIAL_EXTENSION_DAYS) {
            throw new OnBehalfRefused("EXTENSION_LIMIT", "This trial already has " + r.days()
                    + " extra days; at most " + BillingLaunch.MAX_TRIAL_EXTENSION_DAYS + " in total.");
        }
        Instant to = BillingLaunch.trialEndsAt(jdbc, tenantId, after);
        return new Change(r.subscriptionId(), r.end(), to, r.days(), after, days, days);
    }

    /** Dry run of "Undo last extension" (caller's transaction + tenant context). */
    public Change planUndo(UUID tenantId) {
        Row r = running(tenantId);
        if (r.last() == null) {
            throw new OnBehalfRefused("NOTHING_TO_UNDO", "There is no trial extension to undo.");
        }
        int after = r.days() - r.last();
        Instant to = BillingLaunch.trialEndsAt(jdbc, tenantId, after);
        if (!to.isAfter(Instant.now())) {
            throw new OnBehalfRefused("UNDO_WOULD_END_TRIAL",
                    "Without that extension the trial would already have ended — undo refused.");
        }
        return new Change(r.subscriptionId(), r.end(), to, r.days(), after, null, -r.last());
    }

    public Change extend(UUID tenantId, int days, BillingActor actor, String mode) {
        return apply(tenantId, actor, mode, true, days);
    }

    public Change undo(UUID tenantId, BillingActor actor, String mode) {
        return apply(tenantId, actor, mode, false, 0);
    }

    private Change apply(UUID tenantId, BillingActor actor, String mode, boolean extend, int days) {
        if (actor == null) throw new IllegalArgumentException("actor");
        return TenantContext.runAs(tenantId, () -> tx.execute(s -> {
            jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", tenantId + ":billing-checkout");
            if (actor.alreadyApplied(jdbc, tenantId)) {
                throw new OnBehalfRefused("ALREADY_APPLIED", "This action was already applied.");
            }
            Change c = extend ? planExtend(tenantId, days) : planUndo(tenantId);
            if (!new BillingSubscriptionWriter(jdbc).setTrialExtension(tenantId, c.subscriptionId(), c.fromEnd(),
                    c.toEnd(), c.daysAfter(), c.lastAfter())) {
                throw new OnBehalfRefused("TRIAL_CHANGED", "The trial changed meanwhile — review again.");
            }
            ObjectNode d = JSON.createObjectNode();
            d.put("from", c.fromEnd().toString());
            d.put("to", c.toEnd().toString());
            d.put("days", c.changeDays());
            d.put("extension_days_total", c.daysAfter());
            actor.ledger(jdbc, tenantId, c.subscriptionId(), extend ? "trial_extended" : "trial_extension_undone", d);
            ObjectNode n = JSON.createObjectNode();
            java.time.LocalDate first = c.toEnd().atZone(BillingLaunch.CAIRO).toLocalDate();
            n.put("paid_start_date", first.toString());
            n.put("last_day", first.minusDays(1).toString());
            notices.queue(tenantId, "trial_extended", "A5B:" + actor.adminRunId(), mode, n);
            log.info("billing trial {} tenant={} {} → {} (total extension {} days)", extend ? "extended" : "extension undone",
                    tenantId, c.fromEnd(), c.toEnd(), c.daysAfter());
            return c;
        }));
    }

    private record Row(UUID subscriptionId, Instant end, int days, Integer last) {}

    private Row running(UUID tenantId) {
        if (!settings.enabled()) {
            throw new OnBehalfRefused("TRIAL_OFF", "Trials are switched off (TRACED_BILLING_TRIAL_ENABLED).");
        }
        if (!BillingRollout.includedTenant(jdbc, tenantId)) {
            throw new OnBehalfRefused("NOT_BILLED", "This merchant isn't billed (demo, review or exempt).");
        }
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT id, state, trial_ends_at, trial_extension_days, trial_extension_last_days
                  FROM billing_subscriptions WHERE tenant_id = ?""", tenantId);
        if (rows.isEmpty() || !"trialing".equals(rows.get(0).get("state")) || rows.get(0).get("trial_ends_at") == null) {
            throw new OnBehalfRefused("NOT_TRIALING", "This merchant isn't on a trial.");
        }
        Map<String, Object> r = rows.get(0);
        Instant end = ((Timestamp) r.get("trial_ends_at")).toInstant();
        if (!end.isAfter(Instant.now())) {
            throw new OnBehalfRefused("TRIAL_ENDED", "The trial has already ended — it can't be extended.");
        }
        int days = ((Number) r.get("trial_extension_days")).intValue();
        Integer last = r.get("trial_extension_last_days") == null ? null
                : ((Number) r.get("trial_extension_last_days")).intValue();
        Instant expected = BillingLaunch.trialEndsAt(jdbc, tenantId, days);
        if (!end.equals(expected)) {
            throw new OnBehalfRefused("TRIAL_END_UNEXPECTED",
                    "This trial's end isn't the standard date — change it with an ops script, not here.");
        }
        return new Row((UUID) r.get("id"), end, days, last);
    }
}
