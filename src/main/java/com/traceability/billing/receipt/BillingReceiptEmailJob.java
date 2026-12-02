package com.traceability.billing.receipt;

import org.jobrunr.jobs.annotations.Job;
import org.jobrunr.scheduling.JobScheduler;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Kashier S5b — sends one receipt email. Arguments: tenant id + receipt id only. {@code retries = 0}: the send is
 * guarded by its claim, and a definite failure is re-sent by {@link BillingReceiptSweepJob}, never by JobRunr.
 */
@Component
public class BillingReceiptEmailJob {

    private final BillingReceiptSender sender;

    public BillingReceiptEmailJob(BillingReceiptSender sender) {
        this.sender = sender;
    }

    @Job(name = "Billing receipt email %1", retries = 0)
    public void send(UUID tenantId, UUID receiptId) {
        sender.send(tenantId, receiptId);
    }

    public static void enqueue(JobScheduler jobs, UUID tenantId, UUID receiptId) {
        jobs.<BillingReceiptEmailJob>enqueue(j -> j.send(tenantId, receiptId));
    }
}
