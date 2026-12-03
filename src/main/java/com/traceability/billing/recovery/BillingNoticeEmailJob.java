package com.traceability.billing.recovery;

import org.jobrunr.jobs.annotations.Job;
import org.jobrunr.scheduling.JobScheduler;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Kashier S6a — sends one owner notice. Arguments: tenant id + notice id only. {@code retries = 0}: the send is guarded
 * by its claim; a definite failure is re-sent by {@link BillingNoticeSweepJob}, never by JobRunr.
 */
@Component
public class BillingNoticeEmailJob {

    private final BillingNoticeSender sender;

    public BillingNoticeEmailJob(BillingNoticeSender sender) {
        this.sender = sender;
    }

    @Job(name = "Billing owner notice %1", retries = 0)
    public void send(UUID tenantId, UUID noticeId) {
        sender.send(tenantId, noticeId);
    }

    public static void enqueue(JobScheduler jobs, UUID tenantId, UUID noticeId) {
        jobs.<BillingNoticeEmailJob>enqueue(j -> j.send(tenantId, noticeId));
    }
}
