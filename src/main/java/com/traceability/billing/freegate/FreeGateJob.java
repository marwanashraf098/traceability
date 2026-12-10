package com.traceability.billing.freegate;

import com.traceability.tenancy.TenantContext;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.jobrunr.jobs.annotations.Job;
import org.jobrunr.jobs.annotations.Recurring;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.flyway.FlywayDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Free plan gate — every 10 minutes (UTC): a confirmed gate past hide time lowers Shopify by its held pieces (the
 * existing plan-hold path); an open gate past its default time applies the default (owner, main warehouse, oldest
 * pieces first) with Shopify at once. Tenant ids only on the owner pool; each tenant under runAs + RLS, its own
 * transaction ({@link FreeGates#runDue} decides).
 */
@Component
@ConditionalOnProperty(name = "org.jobrunr.background-job-server.enabled", havingValue = "true", matchIfMissing = true)
public class FreeGateJob {

    private static final Logger log = LoggerFactory.getLogger(FreeGateJob.class);

    private final FreeGates gates;
    private final JdbcTemplate ownerJdbc;

    public FreeGateJob(FreeGates gates, @FlywayDataSource DataSource ownerDs) {
        this.gates = gates;
        this.ownerJdbc = new JdbcTemplate(ownerDs);
    }

    @Recurring(id = "billing-free-gate", cron = "*/10 * * * *", zoneId = "UTC")
    @Job(name = "Free plan gate: hide time and default")
    public void run() {
        if (!gates.settings().enabled()) return;
        List<UUID> tenants = ownerJdbc.queryForList(FreeGates.DUE_TENANTS_SQL, UUID.class);
        for (UUID tenantId : tenants) {
            try {
                String did = TenantContext.runAs(tenantId, () -> gates.tx().execute(s -> gates.runDue(tenantId)));
                if (did != null) log.info("free gate job tenant={} did={}", tenantId, did);
            } catch (Exception e) {
                log.warn("free gate job failed tenant={} error={}", tenantId, e.getClass().getSimpleName());
            }
        }
    }
}
