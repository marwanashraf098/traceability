package com.traceability.billing.entitlements;

import com.traceability.tenancy.TenantContext;
import org.jobrunr.jobs.annotations.Job;
import org.jobrunr.jobs.annotations.Recurring;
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
 * Kashier S6b — daily at 09:45 Africa/Cairo (a fixed wall-clock job): the owners' 80 % / 100 % plan-limit emails
 * ({@link PlanLimitNotices#sweepTenant}). Tenant ids come from the owner pool; each tenant runs under its own RLS in
 * its own transaction (BillingRollout decides there). Off unless {@code TRACED_ENTITLEMENTS_NOTICES_ENABLED}.
 */
@Component
@ConditionalOnProperty(
    name = "org.jobrunr.background-job-server.enabled",
    havingValue = "true",
    matchIfMissing = true)
public class PlanUsageSweepJob {

    private static final Logger log = LoggerFactory.getLogger(PlanUsageSweepJob.class);

    private final PlanLimitNotices notices;
    private final EntitlementSettings settings;
    private final JdbcTemplate ownerJdbc;
    private final TransactionTemplate tx;

    public PlanUsageSweepJob(PlanLimitNotices notices, EntitlementSettings settings,
                             @FlywayDataSource DataSource ownerDs, PlatformTransactionManager txm) {
        this.notices = notices;
        this.settings = settings;
        this.ownerJdbc = new JdbcTemplate(ownerDs);
        this.tx = new TransactionTemplate(txm);
    }

    @Recurring(id = "billing-plan-usage-notices", cron = "45 9 * * *", zoneId = "Africa/Cairo")
    @Job(name = "Kashier billing — plan limit notices (80 % / 100 %)")
    public void run() {
        sweep();
    }

    /** Returns how many notices were queued. */
    public int sweep() {
        if (!settings.noticesEnabled()) return 0;
        List<UUID> tenants = PlanLimitNotices.sweepTenants(ownerJdbc);
        int queued = 0;
        for (UUID tenantId : tenants) {
            try {
                Integer n = TenantContext.runAs(tenantId, () -> tx.execute(s -> notices.sweepTenant(tenantId)));
                if (n != null) queued += n;
            } catch (RuntimeException e) {
                log.warn("plan limit sweep failed tenant={} error={}", tenantId, e.getClass().getSimpleName());
            }
        }
        PlanLimitNotices.logSwept(tenants.size(), queued);
        return queued;
    }
}
