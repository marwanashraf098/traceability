package com.traceability.billing.plan;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Kashier S7a — plan-change switches, every one off / dry run by default:
 * <ul>
 *   <li>{@code TRACED_BILLING_PLAN_CHANGES_ENABLED} (false): the owner's upgrade / downgrade / cancel / undo endpoints
 *       and the hourly end-of-period job. Off → those endpoints answer 404 and the job does nothing.</li>
 *   <li>{@code TRACED_BILLING_PLAN_CHANGES_DRY_RUN} (TRUE): quotes work; an upgrade / schedule / cancel / undo checks
 *       everything, logs {@code plan change DRY RUN …} and writes nothing, charges nothing; the hourly job logs
 *       {@code would end …} only.</li>
 *   <li>{@code TRACED_BILLING_UNINSTALL_CANCEL_ENABLED} (false): Shopify app uninstall (OAuth app only) → cancel at
 *       period end. Off → the uninstall changes nothing in billing (logged).</li>
 * </ul>
 * Proration settles (the reconciler, the webhook) and the close-billing ops endpoint run whenever Kashier is
 * configured: they only finish what was already claimed, or are an explicit ops action (dry run unless apply).
 */
@Component
public class PlanChangeSettings {

    private final boolean enabled;
    private final boolean dryRun;
    private final boolean uninstallCancelEnabled;
    private final int declinedDailyCap;

    public PlanChangeSettings(
            @Value("${traced.billing.plan-changes.enabled:false}") boolean enabled,
            @Value("${traced.billing.plan-changes.dry-run:true}") boolean dryRun,
            @Value("${traced.billing.plan-changes.uninstall-cancel-enabled:false}") boolean uninstallCancelEnabled,
            @Value("${traced.billing.plan-changes.declined-daily-cap:3}") int declinedDailyCap) {
        if (declinedDailyCap < 1) throw new IllegalArgumentException("declined-daily-cap must be >= 1");
        this.enabled = enabled;
        this.dryRun = dryRun;
        this.uninstallCancelEnabled = uninstallCancelEnabled;
        this.declinedDailyCap = declinedDailyCap;
    }

    public boolean enabled() { return enabled; }

    public boolean dryRun() { return dryRun; }

    public boolean uninstallCancelEnabled() { return uninstallCancelEnabled; }

    /** Declined upgrade charges per Cairo day before the owner must wait until tomorrow. */
    public int declinedDailyCap() { return declinedDailyCap; }
}
