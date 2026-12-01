package com.traceability.billing.webhook;

import com.traceability.billing.kashier.KashierProvider;
import com.traceability.tenancy.TenantContext;
import org.jobrunr.jobs.annotations.Job;
import org.jobrunr.jobs.annotations.Recurring;
import org.jobrunr.scheduling.JobScheduler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.flyway.FlywayDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.List;
import java.util.UUID;

/**
 * Kashier S3 — every 5 minutes (UTC), re-enqueues the read-back of webhooks still 'pending' 10 minutes after they
 * arrived (a lost job, retries used up while Kashier was down). Bounded: at most {@link #BATCH} rows a run, oldest
 * first. The tenant list is a cross-tenant read of tenant ids only, on the owner pool (the RefundDetailsPurgeJob /
 * ReturnPickupBookingSweepJob pattern); the event ids are then read per tenant under runAs + RLS. Off while billing is
 * off everywhere. A re-enqueued job for a row already verified does nothing.
 */
@Component
@ConditionalOnProperty(
    name = "org.jobrunr.background-job-server.enabled",
    havingValue = "true",
    matchIfMissing = true)
public class KashierWebhookSweepJob {

    private static final Logger log = LoggerFactory.getLogger(KashierWebhookSweepJob.class);

    static final int BATCH = 100;
    static final String STALE = "received_at < now() - interval '10 minutes'";

    private final KashierProvider kashier;
    private final JdbcTemplate ownerJdbc;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final JobScheduler jobs;

    public KashierWebhookSweepJob(KashierProvider kashier, @FlywayDataSource DataSource ownerDs, JdbcTemplate jdbc,
                                  PlatformTransactionManager txm, JobScheduler jobs) {
        this.kashier = kashier;
        this.ownerJdbc = new JdbcTemplate(ownerDs);
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txm);
        this.jobs = jobs;
    }

    @Recurring(id = "kashier-webhook-sweep", cron = "*/5 * * * *", zoneId = "UTC")
    @Job(name = "Kashier webhook read-back sweep")
    public void run() {
        sweep();
    }

    /** Returns how many read-backs were re-enqueued. */
    public int sweep() {
        if (!kashier.available()) return 0;
        List<UUID> tenants = ownerJdbc.queryForList(
                "SELECT DISTINCT tenant_id FROM billing_webhook_events WHERE verify_result = 'pending' AND " + STALE,
                UUID.class);
        int left = BATCH;
        int total = 0;
        for (UUID tenantId : tenants) {
            if (left <= 0) break;
            int limit = left;
            List<UUID> ids = TenantContext.runAs(tenantId, () -> tx.execute(s -> jdbc.queryForList(
                    "SELECT id FROM billing_webhook_events WHERE verify_result = 'pending' AND " + STALE
                            + " ORDER BY received_at LIMIT ?", UUID.class, limit)));
            for (UUID id : ids) KashierWebhookReceiver.enqueueVerify(jobs, id, tenantId);
            left -= ids.size();
            total += ids.size();
        }
        if (total > 0) log.info("kashier webhook sweep re-enqueued={}", total);
        return total;
    }
}
