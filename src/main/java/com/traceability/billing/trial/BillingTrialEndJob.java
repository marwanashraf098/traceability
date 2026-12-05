package com.traceability.billing.trial;

import org.jobrunr.jobs.annotations.Job;
import org.jobrunr.jobs.annotations.Recurring;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * Kashier S8 — runs the trial jobs:
 * <ul>
 *   <li>{@link BillingTrialEndService} hourly at :05 UTC (an hourly job — UTC by rule). The end is decided from the
 *       stored instant, never a wall-clock time, so Egypt's clock changes at local midnight can't skip or repeat it;
 *       the limits already flip at the end itself (Entitlements);</li>
 *   <li>{@link BillingTrialReminderService} daily at 10:00 Africa/Cairo (a fixed daily wall-clock job; 10:00 is never
 *       skipped or repeated).</li>
 * </ul>
 * Both are idempotent.
 */
@Component
@ConditionalOnProperty(name = "org.jobrunr.background-job-server.enabled", havingValue = "true", matchIfMissing = true)
public class BillingTrialEndJob {

    private final BillingTrialEndService end;
    private final BillingTrialReminderService reminders;

    public BillingTrialEndJob(BillingTrialEndService end, BillingTrialReminderService reminders) {
        this.end = end;
        this.reminders = reminders;
    }

    @Recurring(id = "billing-trial-end", cron = "5 * * * *", zoneId = "UTC")
    @Job(name = "Kashier billing — trials past their end move to Free (hourly)")
    public void hourly() {
        end.runAt(Instant.now(), "hourly");
    }

    @Recurring(id = "billing-trial-reminders", cron = "0 10 * * *", zoneId = "Africa/Cairo")
    @Job(name = "Kashier billing — trial reminders 7 / 3 / 1 days before the end (10:00 Cairo)")
    public void reminders() {
        reminders.run();
    }
}
