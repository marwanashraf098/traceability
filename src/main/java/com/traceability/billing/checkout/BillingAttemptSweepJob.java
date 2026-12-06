package com.traceability.billing.checkout;

import com.traceability.billing.kashier.KashierProvider;
import com.traceability.tenancy.TenantContext;
import org.jobrunr.jobs.annotations.Job;
import org.jobrunr.jobs.annotations.Recurring;
import org.jobrunr.scheduling.JobScheduler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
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
 * Kashier S4 — every 5 minutes (UTC), settles first-payment attempts still 'pending' 10 minutes after they started:
 * a lost webhook (the payment is found by reading the session back), a session that ran out unpaid (→ expired /
 * declined), a session that was never stored (→ failed). It only ENQUEUES {@link BillingActivationJob} — the same path
 * the webhook takes. Bounded: at most {@link #BATCH} a run, oldest first. Tenant ids come from the owner pool (the
 * KashierWebhookSweepJob pattern), attempt ids are then read per tenant under runAs + RLS. Off while billing is off
 * everywhere.
 */
@Component
@ConditionalOnProperty(
    name = "org.jobrunr.background-job-server.enabled",
    havingValue = "true",
    matchIfMissing = true)
public class BillingAttemptSweepJob {

    private static final Logger log = LoggerFactory.getLogger(BillingAttemptSweepJob.class);

    static final int BATCH = 100;

    private final KashierProvider kashier;
    private final JdbcTemplate ownerJdbc;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final JobScheduler jobs;
    private final long staleSeconds;

    public BillingAttemptSweepJob(KashierProvider kashier, @FlywayDataSource DataSource ownerDs, JdbcTemplate jdbc,
                                  PlatformTransactionManager txm, JobScheduler jobs,
                                  @Value("${traced.billing.checkout.sweep-after-seconds:600}") long staleSeconds) {
        this.kashier = kashier;
        this.ownerJdbc = new JdbcTemplate(ownerDs);
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txm);
        this.jobs = jobs;
        this.staleSeconds = staleSeconds;
    }

    @Recurring(id = "billing-first-payment-sweep", cron = "*/5 * * * *", zoneId = "UTC")
    @Job(name = "Kashier first payment sweep")
    public void run() {
        sweep();
    }

    /** Returns how many attempts were enqueued. */
    public int sweep() {
        if (!kashier.available()) return 0;
        // S6a: "Use another card" sessions (kind 'recovery') and Change card checks (kind 'card_verify') are settled the
        // same way — a HELD card check (waiting for a renewal / proration) is asked again every run.
        String stale = "kind IN ('first', 'recovery', 'card_verify') AND status = 'pending' "
                + "AND created_at < now() - make_interval(secs => ?)";
        List<UUID> tenants = ownerJdbc.queryForList(
                "SELECT DISTINCT tenant_id FROM billing_charge_attempts WHERE " + stale, UUID.class, staleSeconds);
        int left = BATCH;
        int total = 0;
        for (UUID tenantId : tenants) {
            if (left <= 0) break;
            int limit = left;
            List<UUID> ids = TenantContext.runAs(tenantId, () -> tx.execute(s -> jdbc.queryForList(
                    "SELECT id FROM billing_charge_attempts WHERE " + stale + " ORDER BY created_at LIMIT ?",
                    UUID.class, staleSeconds, limit)));
            for (UUID id : ids) BillingActivationJob.enqueue(jobs, tenantId, id, "sweep");
            left -= ids.size();
            total += ids.size();
        }
        if (total > 0) log.info("billing first payment sweep enqueued={}", total);
        return total;
    }
}
