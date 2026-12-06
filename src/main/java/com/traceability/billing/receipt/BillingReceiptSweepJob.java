package com.traceability.billing.receipt;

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
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Kashier S5b — every 10 minutes (UTC):
 * <ol>
 *   <li><b>Missing receipts</b>: a succeeded first / renewal attempt settled AFTER this feature's migration ran
 *       (flyway_schema_history: the {@code billing_receipts} script's installed_on — past charges never get one) and at
 *       least {@code missing-after} ago, with no receipt → issued now ({@link BillingReceipts#issueLate}; its number may
 *       be out of payment order — accepted) and its email enqueued.</li>
 *   <li><b>Unsent</b>: 'queued' for {@code queued-after} (a lost enqueue) or 'failed' with attempts left and its
 *       backoff passed since the last try (retry-after × 2^(attempts − 1), at most retry-cap, at least quota-retry
 *       after a quota refusal) → the email job is enqueued again (its claim keeps it to one send).</li>
 *   <li><b>Stuck</b>: 'sending' for {@code stuck-after} (a crash mid-send) → 'unknown', never re-sent, operators
 *       alerted once.</li>
 * </ol>
 * Tenant ids are read cross-tenant on the owner pool (ids only — the KashierWebhookSweepJob pattern); every row is then
 * read and written per tenant under runAs + RLS. Bounded: {@link #BATCH} rows per step per run.
 */
@Component
@ConditionalOnProperty(
    name = "org.jobrunr.background-job-server.enabled",
    havingValue = "true",
    matchIfMissing = true)
public class BillingReceiptSweepJob {

    private static final Logger log = LoggerFactory.getLogger(BillingReceiptSweepJob.class);

    static final int BATCH = 100;

    /** The migration that introduced receipts — by script name, so a renumbering doesn't break it. */
    static final String CUTOFF_SQL = """
            SELECT installed_on::timestamptz FROM flyway_schema_history
             WHERE script LIKE 'V%\\_\\_billing\\_receipts.sql' AND success
             ORDER BY installed_rank DESC LIMIT 1
            """;

    static final String MISSING_SQL = """
            a.status = 'succeeded' AND a.kind IN ('first', 'renewal', 'recovery', 'proration', 'card_verify') AND a.settled_at >= ?
            AND a.settled_at < now() - make_interval(secs => ?)
            AND NOT EXISTS (SELECT 1 FROM billing_receipts r WHERE r.attempt_id = a.id)
            """;

    static final String UNSENT_SQL = """
            ((send_status = 'queued' AND issued_at < now() - make_interval(secs => ?))
             OR (send_status = 'failed' AND send_attempts < ?
                 AND send_started_at < now() - GREATEST(
                     LEAST(make_interval(secs => ?) * power(2, GREATEST(send_attempts, 1) - 1),
                           make_interval(secs => ?)),
                     CASE WHEN last_send_error LIKE 'quota%' THEN make_interval(secs => ?) ELSE interval '0' END)))
            """;

    static final String STUCK_SQL = "send_status = 'sending' AND send_started_at < now() - make_interval(secs => ?)";

    public record Result(int issued, int resent, int stuck) {}

    private final BillingReceipts receipts;
    private final BillingReceiptSettings settings;
    private final BillingRenewalAlerter alerter;
    private final JdbcTemplate ownerJdbc;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final JobScheduler jobs;

    public BillingReceiptSweepJob(BillingReceipts receipts, BillingReceiptSettings settings,
                                  BillingRenewalAlerter alerter, @FlywayDataSource DataSource ownerDs, JdbcTemplate jdbc,
                                  PlatformTransactionManager txm, JobScheduler jobs) {
        this.receipts = receipts;
        this.settings = settings;
        this.alerter = alerter;
        this.ownerJdbc = new JdbcTemplate(ownerDs);
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txm);
        this.jobs = jobs;
    }

    @Recurring(id = "billing-receipts-sweep", cron = "*/10 * * * *", zoneId = "UTC")
    @Job(name = "Billing receipts sweep")
    public void run() {
        sweep();
    }

    public Result sweep() {
        int issued = issueMissing();
        int resent = resendUnsent();
        int stuck = markStuck();
        if (issued + resent + stuck > 0) {
            log.info("billing receipts sweep issued={} resent={} stuck={}", issued, resent, stuck);
        }
        return new Result(issued, resent, stuck);
    }

    int issueMissing() {
        List<OffsetDateTime> cut = ownerJdbc.queryForList(CUTOFF_SQL, OffsetDateTime.class);
        if (cut.isEmpty() || cut.get(0) == null) return 0;
        OffsetDateTime cutoff = cut.get(0);
        long after = settings.missingAfter().toSeconds();
        List<UUID> tenants = ownerJdbc.queryForList(
                "SELECT DISTINCT a.tenant_id FROM billing_charge_attempts a WHERE " + MISSING_SQL, UUID.class,
                cutoff, after);
        int left = BATCH;
        int total = 0;
        for (UUID tenantId : tenants) {
            if (left <= 0) break;
            int limit = left;
            List<UUID> ids = TenantContext.runAs(tenantId, () -> tx.execute(s -> jdbc.queryForList(
                    "SELECT a.id FROM billing_charge_attempts a WHERE a.tenant_id = ? AND " + MISSING_SQL
                            + " ORDER BY a.settled_at, a.id LIMIT ?", UUID.class, tenantId, cutoff, after, limit)));
            for (UUID id : ids) {
                if (receipts.issueLate(tenantId, id) != null) total++;
            }
            left -= ids.size();
        }
        return total;
    }

    int resendUnsent() {
        Object[] p = {settings.queuedAfter().toSeconds(), settings.maxAttempts(), settings.retryAfter().toSeconds(),
                settings.retryCap().toSeconds(), settings.quotaRetry().toSeconds()};
        List<UUID> tenants = ownerJdbc.queryForList(
                "SELECT DISTINCT tenant_id FROM billing_receipts WHERE " + UNSENT_SQL, UUID.class, p);
        int left = BATCH;
        int total = 0;
        for (UUID tenantId : tenants) {
            if (left <= 0) break;
            int limit = left;
            List<UUID> ids = TenantContext.runAs(tenantId, () -> tx.execute(s -> jdbc.queryForList(
                    "SELECT id FROM billing_receipts WHERE tenant_id = ? AND " + UNSENT_SQL
                            + " ORDER BY issued_at, id LIMIT ?", UUID.class, tenantId, p[0], p[1], p[2], p[3], p[4],
                    limit)));
            for (UUID id : ids) BillingReceiptEmailJob.enqueue(jobs, tenantId, id);
            left -= ids.size();
            total += ids.size();
        }
        return total;
    }

    int markStuck() {
        long after = settings.stuckAfter().toSeconds();
        List<UUID> tenants = ownerJdbc.queryForList(
                "SELECT DISTINCT tenant_id FROM billing_receipts WHERE " + STUCK_SQL, UUID.class, after);
        List<String> lines = new ArrayList<>();
        for (UUID tenantId : tenants) {
            List<String> numbers = TenantContext.runAs(tenantId, () -> tx.execute(s -> jdbc.queryForList(
                    "UPDATE billing_receipts SET send_status = 'unknown' WHERE tenant_id = ? AND " + STUCK_SQL
                            + " RETURNING receipt_number", String.class, tenantId, after)));
            for (String n : numbers) lines.add("tenant " + tenantId + ", receipt " + n);
        }
        if (!lines.isEmpty()) {
            log.warn("billing receipts: {} email(s) stuck while sending — marked unknown, not re-sent", lines.size());
            alerter.alert("Receipt email may not have been sent",
                    "These receipt emails were being sent when the server stopped; Traced can't tell whether they "
                            + "went out, so they will not be sent again. Check with the owner if needed:\n"
                            + String.join("\n", lines));
        }
        return lines.size();
    }
}
