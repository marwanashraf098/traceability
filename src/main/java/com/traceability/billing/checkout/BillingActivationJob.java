package com.traceability.billing.checkout;

import org.jobrunr.jobs.annotations.Job;
import org.jobrunr.scheduling.JobScheduler;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Kashier S4 — JobRunr entry for {@link BillingActivationService#settle}. Arguments: tenant id + attempt id + a source
 * label only — never a token, key or body. Idempotent (every write is guarded by status = 'pending'; the Kashier calls
 * are reads), so JobRunr may retry it: a Kashier failure throws and is retried 3 times; an attempt still pending after
 * that is picked up again by {@link BillingAttemptSweepJob}.
 */
@Component
public class BillingActivationJob {

    private final BillingActivationService service;

    public BillingActivationJob(BillingActivationService service) {
        this.service = service;
    }

    @Job(name = "Kashier first payment — settle attempt %1", retries = 3)
    public void settle(UUID tenantId, UUID attemptId, String source) {
        service.settle(tenantId, attemptId, source);
    }

    public static void enqueue(JobScheduler jobs, UUID tenantId, UUID attemptId, String source) {
        jobs.<BillingActivationJob>enqueue(j -> j.settle(tenantId, attemptId, source));
    }
}
