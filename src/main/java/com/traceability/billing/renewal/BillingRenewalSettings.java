package com.traceability.billing.renewal;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Kashier S5 — renewal switches. {@code KASHIER_RENEWALS_ENABLED} (default false) turns the daily charge job on;
 * {@code TRACED_BILLING_RENEWALS_DRY_RUN} (default TRUE) makes it only log who would be charged and how much, writing
 * nothing. The reconciler, the webhook settle and the needs-review reminder run whenever Kashier is configured: they
 * only settle attempts that already exist and never charge.
 */
@Component
public class BillingRenewalSettings {

    private final boolean enabled;
    private final boolean dryRun;
    private final Duration unsentStale;
    private final Duration pendingCheckAfter;
    private final Duration notFoundWindow;
    private final int failedCap;

    public BillingRenewalSettings(
            @Value("${traced.billing.renewals.enabled:false}") boolean enabled,
            @Value("${traced.billing.renewals.dry-run:true}") boolean dryRun,
            @Value("${traced.billing.renewals.unsent-stale-seconds:900}") long unsentStaleSeconds,
            @Value("${traced.billing.renewals.pending-check-after-seconds:300}") long pendingCheckAfterSeconds,
            @Value("${traced.billing.renewals.not-found-window-seconds:86400}") long notFoundWindowSeconds,
            @Value("${traced.billing.renewals.failed-cap:3}") int failedCap) {
        if (failedCap < 1) throw new IllegalArgumentException("traced.billing.renewals.failed-cap must be >= 1");
        this.enabled = enabled;
        this.dryRun = dryRun;
        this.unsentStale = Duration.ofSeconds(unsentStaleSeconds);
        this.pendingCheckAfter = Duration.ofSeconds(pendingCheckAfterSeconds);
        this.notFoundWindow = Duration.ofSeconds(notFoundWindowSeconds);
        this.failedCap = failedCap;
    }

    public boolean enabled() { return enabled; }

    public boolean dryRun() { return dryRun; }

    /** A claimed attempt still without send_started_at after this was never sent → failed 'not_sent'. */
    public Duration unsentStale() { return unsentStale; }

    /** A 'pending' attempt is looked up by the reconciler once its send started this long ago. */
    public Duration pendingCheckAfter() { return pendingCheckAfter; }

    /** NOT_FOUND at Kashier for this long after the send started → needs_review (never auto-failed). */
    public Duration notFoundWindow() { return notFoundWindow; }

    /** This many non-charging failures in a row on one period (not sent / rejected) → needs_review. */
    public int failedCap() { return failedCap; }
}
