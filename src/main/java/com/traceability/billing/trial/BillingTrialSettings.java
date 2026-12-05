package com.traceability.billing.trial;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Kashier S8 — free-trial switches. Defaults: nothing happens.
 * <ul>
 *   <li>{@code TRACED_BILLING_TRIAL_ENABLED} (false) — new tenants get a trial row at signup, the trial bar (/me
 *       {@code billingTrial}), the trial backfill ops endpoint and the trial-end job. Off = exactly the behaviour before
 *       S8 (no trial rows; a tenant with no row stays unlimited until its paid start date). Shopify domain claims are
 *       recorded whatever this says (a record, not a behaviour).</li>
 *   <li>{@code TRACED_BILLING_TRIAL_END_DRY_RUN} (TRUE) — the trial-end job only logs
 *       {@code trial end WOULD MOVE tenant=… to Free}; nothing is written.</li>
 *   <li>{@code TRACED_BILLING_TRIAL_NOTICES_ENABLED} (false) — the reminder (7 / 3 / 1 days) and "trial ended" emails.</li>
 * </ul>
 */
@Component
public class BillingTrialSettings {

    private volatile boolean enabled;
    private volatile boolean endDryRun;
    private volatile boolean noticesEnabled;

    public BillingTrialSettings(@Value("${traced.billing.trial.enabled:false}") boolean enabled,
                                @Value("${traced.billing.trial.end-dry-run:true}") boolean endDryRun,
                                @Value("${traced.billing.trial.notices-enabled:false}") boolean noticesEnabled) {
        this.enabled = enabled;
        this.endDryRun = endDryRun;
        this.noticesEnabled = noticesEnabled;
    }

    public boolean enabled() { return enabled; }

    public boolean endDryRun() { return endDryRun; }

    public boolean noticesEnabled() { return noticesEnabled; }

    /** Tests only: flip the switches for one test (the properties set the real values). */
    public void setForTest(boolean enabled, boolean endDryRun, boolean noticesEnabled) {
        this.enabled = enabled;
        this.endDryRun = endDryRun;
        this.noticesEnabled = noticesEnabled;
    }
}
