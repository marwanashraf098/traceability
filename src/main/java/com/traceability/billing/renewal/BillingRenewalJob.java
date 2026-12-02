package com.traceability.billing.renewal;

import com.traceability.billing.BillingPeriods;
import com.traceability.billing.BillingRenewals;
import com.traceability.billing.kashier.KashierProvider;
import org.jobrunr.jobs.annotations.Job;
import org.jobrunr.jobs.annotations.Recurring;
import org.jobrunr.scheduling.JobScheduler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.flyway.FlywayDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Kashier S5 — the daily renewal run, 10:00 Africa/Cairo (a fixed daily wall-clock job, so the Cairo zone is allowed by
 * RecurringJobZonesTest; Egypt changes its clocks at local midnight, so 10:00 is never skipped or repeated). Daytime on
 * purpose: an owner whose card is declined can still "Pay now" before S6's 3 AM downgrade.
 *
 * <p>Picks subscriptions with {@link BillingRenewals#DUE_SQL} (active only, the running mode only, period ending
 * before the start of tomorrow in Cairo) on the owner pool — ids only — and enqueues ONE
 * {@link BillingRenewalChargeJob} per subscription. Off unless {@code KASHIER_RENEWALS_ENABLED}. In dry run the checks
 * run here directly (reads only) and log who would be charged; nothing is enqueued or written.
 */
@Component
@ConditionalOnProperty(
    name = "org.jobrunr.background-job-server.enabled",
    havingValue = "true",
    matchIfMissing = true)
public class BillingRenewalJob {

    private static final Logger log = LoggerFactory.getLogger(BillingRenewalJob.class);

    private final KashierProvider kashier;
    private final BillingRenewalSettings settings;
    private final BillingRenewalService service;
    private final JdbcTemplate ownerJdbc;
    private final JobScheduler jobs;

    public BillingRenewalJob(KashierProvider kashier, BillingRenewalSettings settings, BillingRenewalService service,
                             @FlywayDataSource DataSource ownerDs, JobScheduler jobs) {
        this.kashier = kashier;
        this.settings = settings;
        this.service = service;
        this.ownerJdbc = new JdbcTemplate(ownerDs);
        this.jobs = jobs;
    }

    @Recurring(id = "billing-renewals-daily", cron = "0 10 * * *", zoneId = "Africa/Cairo")
    @Job(name = "Kashier renewals — daily run")
    public void run() {
        runAt(Instant.now());
    }

    /** A due subscription (ids only). */
    public record Due(UUID id, UUID tenantId) {}

    /** The subscriptions due at {@code now} in the running mode ({@link BillingRenewals#DUE_SQL}). */
    public List<Due> due(Instant now) {
        return ownerJdbc.query(BillingRenewals.DUE_SQL,
                (rs, i) -> new Due(rs.getObject("id", UUID.class), rs.getObject("tenant_id", UUID.class)),
                service.runningMode(), BillingPeriods.dueCutoff(now));
    }

    /** Returns how many subscriptions were due. */
    public int runAt(Instant now) {
        if (!kashier.available()) return 0;
        if (!settings.enabled()) {
            log.info("billing renewals: KASHIER_RENEWALS_ENABLED is off — nothing charged");
            return 0;
        }
        String mode = service.runningMode();
        OffsetDateTime cutoff = BillingPeriods.dueCutoff(now);
        List<Due> due = due(now);
        for (Due d : due) {
            if (settings.dryRun()) {
                service.renew(d.tenantId(), d.id(), cutoff, "daily", true);
            } else {
                BillingRenewalChargeJob.enqueue(jobs, d.tenantId(), d.id());
            }
        }
        log.info("billing renewals daily run mode={} due={} dry_run={}", mode, due.size(), settings.dryRun());
        return due.size();
    }
}
