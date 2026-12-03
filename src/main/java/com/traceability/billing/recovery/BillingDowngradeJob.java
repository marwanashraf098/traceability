package com.traceability.billing.recovery;

import org.jobrunr.jobs.annotations.Job;
import org.jobrunr.jobs.annotations.Recurring;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * Kashier S6a — runs {@link BillingDowngradeService}:
 * <ul>
 *   <li>nightly at 03:00 Africa/Cairo (a fixed daily wall-clock job; Egypt changes clocks at local midnight, so 03:00
 *       is never skipped or repeated);</li>
 *   <li>hourly catch-up at :15 UTC (an hourly job — UTC by rule) for a subscription whose in-flight attempt settled
 *       without money after 03:00, or a run the server missed.</li>
 * </ul>
 * Both are idempotent (the move is guarded on {@code past_due_since}).
 */
@Component
@ConditionalOnProperty(
    name = "org.jobrunr.background-job-server.enabled",
    havingValue = "true",
    matchIfMissing = true)
public class BillingDowngradeJob {

    private final BillingDowngradeService service;

    public BillingDowngradeJob(BillingDowngradeService service) {
        this.service = service;
    }

    @Recurring(id = "billing-downgrade-nightly", cron = "0 3 * * *", zoneId = "Africa/Cairo")
    @Job(name = "Kashier billing — move unpaid subscriptions to Free (03:00 Cairo)")
    public void nightly() {
        service.runAt(Instant.now(), "nightly");
    }

    @Recurring(id = "billing-downgrade-catchup", cron = "15 * * * *", zoneId = "UTC")
    @Job(name = "Kashier billing — move unpaid subscriptions to Free (hourly catch-up)")
    public void catchUp() {
        service.runAt(Instant.now(), "catchup");
    }
}
