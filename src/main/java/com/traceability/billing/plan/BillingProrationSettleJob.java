package com.traceability.billing.plan;

import org.jobrunr.jobs.annotations.Job;
import org.jobrunr.scheduling.JobScheduler;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Kashier S7a — settles one open upgrade (proration) attempt from Kashier's order for its exact reference (enqueued by
 * the S3 webhook read-back for a confirmed {@code pay}). Lookup only — it never charges — so JobRunr may retry it.
 */
@Component
public class BillingProrationSettleJob {

    private final BillingPlanChangeService service;

    public BillingProrationSettleJob(BillingPlanChangeService service) {
        this.service = service;
    }

    @Job(name = "Kashier upgrade — settle attempt %1", retries = 3)
    public void settle(UUID tenantId, UUID attemptId, String source) {
        service.settleByLookup(tenantId, attemptId, null, source);
    }

    public static void enqueue(JobScheduler jobs, UUID tenantId, UUID attemptId, String source) {
        jobs.<BillingProrationSettleJob>enqueue(j -> j.settle(tenantId, attemptId, source));
    }
}
