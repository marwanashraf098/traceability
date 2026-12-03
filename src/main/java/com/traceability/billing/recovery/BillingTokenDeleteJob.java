package com.traceability.billing.recovery;

import org.jobrunr.jobs.annotations.Job;
import org.jobrunr.scheduling.JobScheduler;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Kashier S6a — deletes one replaced card's token at Kashier. Arguments: tenant id + payment method id only (never the
 * token). {@code retries = 0}: {@link BillingRecoverySweepJob} retries, capped by the attempt counter.
 */
@Component
public class BillingTokenDeleteJob {

    private final BillingTokenDeletion deletion;

    public BillingTokenDeleteJob(BillingTokenDeletion deletion) {
        this.deletion = deletion;
    }

    @Job(name = "Kashier — delete replaced card token %1", retries = 0)
    public void delete(UUID tenantId, UUID paymentMethodId) {
        deletion.delete(tenantId, paymentMethodId);
    }

    public static void enqueue(JobScheduler jobs, UUID tenantId, UUID paymentMethodId) {
        jobs.<BillingTokenDeleteJob>enqueue(j -> j.delete(tenantId, paymentMethodId));
    }
}
