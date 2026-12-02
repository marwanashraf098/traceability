package com.traceability.billing.renewal;

import org.jobrunr.jobs.annotations.Job;
import org.jobrunr.scheduling.JobScheduler;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Kashier S5 — settles one open renewal attempt from Kashier's order for its exact reference (enqueued by the S3
 * webhook read-back for a confirmed renewal {@code pay}). Lookup only — it never charges — so JobRunr may retry it.
 * Arguments: tenant id + attempt id + a source label.
 */
@Component
public class BillingRenewalSettleJob {

    private final BillingRenewalService service;

    public BillingRenewalSettleJob(BillingRenewalService service) {
        this.service = service;
    }

    @Job(name = "Kashier renewal — settle attempt %1", retries = 3)
    public void settle(UUID tenantId, UUID attemptId, String source) {
        service.settleByLookup(tenantId, attemptId, null, source);
    }

    public static void enqueue(JobScheduler jobs, UUID tenantId, UUID attemptId, String source) {
        jobs.<BillingRenewalSettleJob>enqueue(j -> j.settle(tenantId, attemptId, source));
    }
}
