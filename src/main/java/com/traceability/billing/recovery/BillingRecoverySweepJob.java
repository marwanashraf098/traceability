package com.traceability.billing.recovery;

import com.traceability.billing.renewal.BillingRenewalAlerter;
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
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Kashier S6a — every 10 minutes (UTC):
 * <ol>
 *   <li><b>Old card tokens</b> still not deleted at Kashier (a failed or never-run delete after "Use another card"),
 *       with tries left and {@code retry-after × tries} since the last one → {@link BillingTokenDeleteJob} again.</li>
 *   <li><b>Unsent notices</b>: 'queued' for {@code retry-after} (a lost enqueue) or 'failed' with tries left and
 *       its backoff passed (retry-after × 2^(attempts − 1), at most retry-cap, at least quota-retry after a quota
 *       refusal) → {@link BillingNoticeEmailJob} again (its claim keeps it to one send). The last failed try alerts
 *       operators once (BillingNoticeSender).</li>
 *   <li><b>Stuck notices</b>: 'sending' for {@code stuck-after} → 'unknown', never re-sent, operators alerted once.</li>
 * </ol>
 * Tenant ids come from the owner pool (ids only); every row is read and written per tenant under runAs + RLS.
 */
@Component
@ConditionalOnProperty(
    name = "org.jobrunr.background-job-server.enabled",
    havingValue = "true",
    matchIfMissing = true)
public class BillingRecoverySweepJob {

    private static final Logger log = LoggerFactory.getLogger(BillingRecoverySweepJob.class);

    static final int BATCH = 100;

    static final String TOKEN_SQL = """
            status = 'deleted' AND kashier_delete_requested_at IS NOT NULL AND kashier_token_deleted_at IS NULL
            AND kashier_delete_attempts < ?
            AND kashier_delete_requested_at < now() - make_interval(secs => ?) * GREATEST(kashier_delete_attempts, 1)
            """;

    static final String UNSENT_SQL = """
            ((send_status = 'queued' AND created_at < now() - make_interval(secs => ?))
             OR (send_status = 'failed' AND send_attempts < ?
                 AND send_started_at < now() - GREATEST(
                     LEAST(make_interval(secs => ?) * power(2, GREATEST(send_attempts, 1) - 1),
                           make_interval(secs => ?)),
                     CASE WHEN last_send_error LIKE 'quota%' THEN make_interval(secs => ?) ELSE interval '0' END)))
            """;

    static final String STUCK_SQL = "send_status = 'sending' AND send_started_at < now() - make_interval(secs => ?)";

    public record Result(int tokens, int resent, int stuck) {}

    private final BillingRecoverySettings settings;
    private final BillingRenewalAlerter alerter;
    private final JdbcTemplate ownerJdbc;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final JobScheduler jobs;

    public BillingRecoverySweepJob(BillingRecoverySettings settings, BillingRenewalAlerter alerter,
                                   @FlywayDataSource DataSource ownerDs, JdbcTemplate jdbc,
                                   PlatformTransactionManager txm, JobScheduler jobs) {
        this.settings = settings;
        this.alerter = alerter;
        this.ownerJdbc = new JdbcTemplate(ownerDs);
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txm);
        this.jobs = jobs;
    }

    @Recurring(id = "billing-recovery-sweep", cron = "*/10 * * * *", zoneId = "UTC")
    @Job(name = "Billing failed-payments sweep (old card tokens, owner notices)")
    public void run() {
        sweep();
    }

    public Result sweep() {
        int tokens = retryTokenDeletes();
        int resent = resendNotices();
        int stuck = markStuck();
        if (tokens + resent + stuck > 0) {
            log.info("billing recovery sweep token_deletes={} notices_resent={} notices_stuck={}", tokens, resent, stuck);
        }
        return new Result(tokens, resent, stuck);
    }

    int retryTokenDeletes() {
        Object[] p = {settings.tokenDeleteMaxAttempts(), settings.noticeRetryAfter().toSeconds()};
        List<UUID> tenants = ownerJdbc.queryForList(
                "SELECT DISTINCT tenant_id FROM billing_payment_methods WHERE " + TOKEN_SQL, UUID.class, p);
        int total = 0;
        for (UUID tenantId : tenants) {
            if (total >= BATCH) break;
            int limit = BATCH - total;
            List<UUID> ids = TenantContext.runAs(tenantId, () -> tx.execute(s -> jdbc.queryForList(
                    "SELECT id FROM billing_payment_methods WHERE tenant_id = ? AND " + TOKEN_SQL
                            + " ORDER BY kashier_delete_requested_at, id LIMIT ?", UUID.class, tenantId, p[0], p[1],
                    limit)));
            for (UUID id : ids) BillingTokenDeleteJob.enqueue(jobs, tenantId, id);
            total += ids.size();
        }
        return total;
    }

    int resendNotices() {
        long retry = settings.noticeRetryAfter().toSeconds();
        Object[] p = {retry, settings.noticeMaxAttempts(), retry, settings.noticeRetryCap().toSeconds(),
                settings.noticeQuotaRetry().toSeconds()};
        List<UUID> tenants = ownerJdbc.queryForList(
                "SELECT DISTINCT tenant_id FROM billing_notices WHERE " + UNSENT_SQL, UUID.class, p);
        int total = 0;
        for (UUID tenantId : tenants) {
            if (total >= BATCH) break;
            int limit = BATCH - total;
            List<UUID> ids = TenantContext.runAs(tenantId, () -> tx.execute(s -> jdbc.queryForList(
                    "SELECT id FROM billing_notices WHERE tenant_id = ? AND " + UNSENT_SQL
                            + " ORDER BY created_at, id LIMIT ?", UUID.class, tenantId, p[0], p[1], p[2], p[3], p[4],
                    limit)));
            for (UUID id : ids) BillingNoticeEmailJob.enqueue(jobs, tenantId, id);
            total += ids.size();
        }
        return total;
    }

    int markStuck() {
        long after = settings.noticeStuckAfter().toSeconds();
        List<UUID> tenants = ownerJdbc.queryForList(
                "SELECT DISTINCT tenant_id FROM billing_notices WHERE " + STUCK_SQL, UUID.class, after);
        List<String> lines = new ArrayList<>();
        for (UUID tenantId : tenants) {
            List<String> rows = TenantContext.runAs(tenantId, () -> tx.execute(s -> jdbc.queryForList(
                    "UPDATE billing_notices SET send_status = 'unknown' WHERE tenant_id = ? AND " + STUCK_SQL
                            + " RETURNING kind || ' ' || id::text", String.class, tenantId, after)));
            for (String r : rows) lines.add("tenant " + tenantId + ", notice " + r);
        }
        if (!lines.isEmpty()) {
            log.warn("billing notices: {} email(s) stuck while sending — marked unknown, not re-sent", lines.size());
            alerter.alert("Owner billing email may not have been sent",
                    "These owner emails were being sent when the server stopped; Traced can't tell whether they went "
                            + "out, so they will not be sent again:\n" + String.join("\n", lines));
        }
        return lines.size();
    }
}
