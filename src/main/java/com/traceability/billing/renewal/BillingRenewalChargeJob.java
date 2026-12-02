package com.traceability.billing.renewal;

import com.traceability.billing.BillingPeriods;
import org.jobrunr.jobs.annotations.Job;
import org.jobrunr.scheduling.JobScheduler;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.UUID;

/**
 * Kashier S5 — charges ONE subscription (enqueued by {@link BillingRenewalJob}). Arguments: tenant id + subscription id
 * only. {@code retries = 0}: JobRunr must never re-run a charge (its default is 10). Even if a run is repeated, the claim
 * (one in-flight attempt per period) and the send_started_at stamp let at most one run reach payWithToken.
 */
@Component
public class BillingRenewalChargeJob {

    private final BillingRenewalService service;
    private final BillingRenewalSettings settings;

    public BillingRenewalChargeJob(BillingRenewalService service, BillingRenewalSettings settings) {
        this.service = service;
        this.settings = settings;
    }

    @Job(name = "Kashier renewal — charge subscription %1", retries = 0)
    public void charge(UUID tenantId, UUID subscriptionId) {
        if (!settings.enabled()) return;
        service.renew(tenantId, subscriptionId, BillingPeriods.dueCutoff(Instant.now()), "daily", settings.dryRun());
    }

    public static void enqueue(JobScheduler jobs, UUID tenantId, UUID subscriptionId) {
        jobs.<BillingRenewalChargeJob>enqueue(j -> j.charge(tenantId, subscriptionId));
    }
}
