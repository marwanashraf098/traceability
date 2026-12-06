package com.traceability.billing.recovery;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.traceability.billing.BillingPeriods;
import com.traceability.billing.BillingRollout;
import com.traceability.billing.kashier.KashierProvider;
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
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Kashier S6a — daily at 09:30 Africa/Cairo (fixed wall-clock): the owners' "your saved card expires soon" notice, for
 * an ACTIVE subscription of the running mode whose next renewal is within {@code card-expiry-days} (30) and whose
 * active card's expiry month ends before that renewal. Once per card + renewal month (the notice key). Nothing is
 * charged or changed; with notices off nothing is written. A card with no stored expiry is skipped.
 */
@Component
@ConditionalOnProperty(
    name = "org.jobrunr.background-job-server.enabled",
    havingValue = "true",
    matchIfMissing = true)
public class BillingCardExpiryJob {

    private static final Logger log = LoggerFactory.getLogger(BillingCardExpiryJob.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final KashierProvider provider;
    private final BillingRollout rollout;
    private final BillingRecoverySettings settings;
    private final BillingNotices notices;
    private final JdbcTemplate ownerJdbc;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    public BillingCardExpiryJob(KashierProvider provider, BillingRollout rollout, BillingRecoverySettings settings,
                                BillingNotices notices, @FlywayDataSource DataSource ownerDs, JdbcTemplate jdbc,
                                PlatformTransactionManager txm) {
        this.provider = provider;
        this.rollout = rollout;
        this.settings = settings;
        this.notices = notices;
        this.ownerJdbc = new JdbcTemplate(ownerDs);
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txm);
    }

    /** Change card — the email's "Change your card" button (optional: a hand-built job has none → old wording). */
    private com.traceability.billing.checkout.BillingCardUpdateSettings cardUpdate;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setCardUpdate(com.traceability.billing.checkout.BillingCardUpdateSettings cardUpdate) {
        this.cardUpdate = cardUpdate;
    }

    @Recurring(id = "billing-card-expiry-notice", cron = "30 9 * * *", zoneId = "Africa/Cairo")
    @Job(name = "Kashier billing — saved card expiring notices")
    public void run() {
        scan(Instant.now());
    }

    /** Returns how many notices were queued. */
    public int scan(Instant now) {
        if (!provider.available() || !settings.noticesEnabled()) return 0;
        String mode = provider.config().mode().name().toLowerCase(Locale.ROOT);
        OffsetDateTime horizon = OffsetDateTime.ofInstant(now.plus(java.time.Duration.ofDays(settings.cardExpiryNoticeDays())), ZoneOffset.UTC);
        List<UUID> tenants = ownerJdbc.queryForList("""
                SELECT tenant_id FROM billing_subscriptions
                 WHERE state = 'active' AND mode = ? AND cancel_at_period_end = false
                   AND current_period_end > now() AND current_period_end <= ?
                """, UUID.class, mode, horizon);
        int queued = 0;
        for (UUID tenantId : tenants) {
            try {
                Boolean q = TenantContext.runAs(tenantId, () -> tx.execute(s -> one(tenantId, mode, horizon)));
                if (Boolean.TRUE.equals(q)) queued++;
            } catch (RuntimeException e) {
                log.warn("billing card expiry scan failed tenant={} error={}", tenantId, e.getClass().getSimpleName());
            }
        }
        if (queued > 0) log.info("billing card expiry notices queued={}", queued);
        return queued;
    }

    /**
     * Test tool X4 — the daily scan's step for ONE tenant, now (caller: runAs + a transaction). Same switches, horizon
     * and notice key as {@link #scan}.
     */
    public boolean scanTenant(UUID tenantId, Instant now) {
        if (!provider.available() || !settings.noticesEnabled()) return false;
        String mode = provider.config().mode().name().toLowerCase(Locale.ROOT);
        OffsetDateTime horizon = OffsetDateTime.ofInstant(now.plus(java.time.Duration.ofDays(settings.cardExpiryNoticeDays())), ZoneOffset.UTC);
        return Boolean.TRUE.equals(one(tenantId, mode, horizon));
    }

    private Boolean one(UUID tenantId, String mode, OffsetDateTime horizon) {
        if (!rollout.on(tenantId)) return false;
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT s.plan_code, s.interval, s.current_period_end, m.id AS pm_id, m.brand, m.last4, m.exp_month,
                       m.exp_year
                  FROM billing_subscriptions s
                  JOIN billing_payment_methods m ON m.tenant_id = s.tenant_id AND m.mode = s.mode AND m.status = 'active'
                 WHERE s.tenant_id = ? AND s.state = 'active' AND s.mode = ? AND s.cancel_at_period_end = false
                   AND s.current_period_end > now() AND s.current_period_end <= ?
                   AND m.exp_month IS NOT NULL AND m.exp_year IS NOT NULL
                """, tenantId, mode, horizon);
        if (rows.isEmpty()) return false;
        Map<String, Object> r = rows.get(0);
        OffsetDateTime renewal = toOdt(r.get("current_period_end"));
        int month = ((Number) r.get("exp_month")).intValue();
        int year = ((Number) r.get("exp_year")).intValue();
        // A card is good through the last day of its expiry month (Cairo).
        Instant cardEnd = YearMonth.of(year, month).plusMonths(1).atDay(1).atStartOfDay(BillingPeriods.CAIRO).toInstant();
        if (cardEnd.isAfter(renewal.toInstant())) return false;
        ObjectNode p = JSON.createObjectNode();
        p.put("plan_code", (String) r.get("plan_code"));
        p.put("interval", (String) r.get("interval"));
        p.put("renewal_at", renewal.toInstant().toString());
        p.put("exp_month", month);
        p.put("exp_year", year);
        if (r.get("brand") != null) p.put("card_brand", (String) r.get("brand"));
        if (r.get("last4") != null) p.put("card_last4", (String) r.get("last4"));
        if (cardUpdate != null && cardUpdate.enabled()) p.put("can_change_card", true);
        YearMonth renewalMonth = YearMonth.from(renewal.atZoneSameInstant(BillingPeriods.CAIRO));
        return notices.queue(tenantId, "card_expiring", r.get("pm_id") + ":" + renewalMonth, mode, p) != null;
    }

    private static OffsetDateTime toOdt(Object v) {
        if (v instanceof OffsetDateTime o) return o;
        if (v instanceof java.sql.Timestamp t) return t.toInstant().atOffset(ZoneOffset.UTC);
        throw new IllegalStateException("unexpected timestamp type");
    }
}
