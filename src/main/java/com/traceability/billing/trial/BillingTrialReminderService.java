package com.traceability.billing.trial;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.traceability.billing.BillingLaunch;
import com.traceability.billing.kashier.KashierProvider;
import com.traceability.billing.recovery.BillingNotices;
import com.traceability.tenancy.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.flyway.FlywayDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Kashier S8 — the owners' trial reminders, 7, 3 and 1 days before the trial ends (bilingual, Arabic first —
 * BillingNoticeEmail). Daily at 10:00 Cairo ({@link BillingTrialEndJob}). Days left = the paid start date − today
 * (Cairo). The reminder sent is the smallest of 7 / 3 / 1 that is ≥ the days left — so a trial that started before
 * S8 went live never gets a late "7 days" with 2 days left (it gets the 3-day one) — once per tenant, threshold and
 * trial end: the {@code billing_notices} key {@code T<threshold>:<paid start date>} (UNIQUE per tenant + kind).
 * Only a running trial of a real merchant with billing on for it ({@link BillingTrials#barTrial}); the switch is
 * {@code TRACED_BILLING_TRIAL_NOTICES_ENABLED} (BillingNotices).
 */
@Component
public class BillingTrialReminderService {

    private static final Logger log = LoggerFactory.getLogger(BillingTrialReminderService.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    static final int[] THRESHOLDS = {1, 3, 7};

    private final BillingTrials trials;
    private final BillingNotices notices;
    private final ObjectProvider<KashierProvider> kashier;
    private final JdbcTemplate ownerJdbc;
    private final TransactionTemplate tx;
    private Clock clock;

    public BillingTrialReminderService(BillingTrials trials, BillingNotices notices,
                                       ObjectProvider<KashierProvider> kashier, @FlywayDataSource DataSource ownerDs,
                                       PlatformTransactionManager txm, Clock clock) {
        this.trials = trials;
        this.notices = notices;
        this.kashier = kashier;
        this.ownerJdbc = new JdbcTemplate(ownerDs);
        this.tx = new TransactionTemplate(txm);
        this.clock = clock;
    }

    /** Tests only. */
    public void setClock(Clock clock) {
        this.clock = clock;
    }

    /** The reminder threshold for {@code daysLeft}: the smallest of 7 / 3 / 1 that is ≥ it; null when none applies. */
    static Integer threshold(long daysLeft) {
        if (daysLeft < 1) return null;
        for (int t : THRESHOLDS) if (daysLeft <= t) return t;
        return null;
    }

    /** One run; returns how many reminders were queued. */
    public int run() {
        if (!trials.settings().enabled() || !trials.settings().noticesEnabled()) return 0;
        Instant now = clock.instant();
        List<Map<String, Object>> rows = ownerJdbc.queryForList("""
                SELECT tenant_id FROM billing_subscriptions
                 WHERE state = 'trialing' AND trial_ends_at > ? AND trial_ends_at <= ?
                 ORDER BY trial_ends_at, tenant_id
                """, Timestamp.from(now), Timestamp.from(now.plus(Duration.ofDays(8))));
        int queued = 0;
        for (Map<String, Object> r : rows) {
            UUID tenantId = (UUID) r.get("tenant_id");
            try {
                Boolean q = TenantContext.runAs(tenantId, () -> tx.execute(s -> remind(tenantId)));
                if (Boolean.TRUE.equals(q)) queued++;
            } catch (RuntimeException e) {
                log.warn("billing trial reminder failed tenant={} error={}", tenantId, e.getClass().getSimpleName());
            }
        }
        if (queued > 0) log.info("billing trial reminders queued={}", queued);
        return queued;
    }

    /**
     * Test tool X4 — the daily run's step for ONE tenant, now (caller: runAs + a transaction). Same switches, same
     * threshold and notice key as {@link #run}.
     */
    public boolean remindTenant(UUID tenantId) {
        if (!trials.settings().enabled() || !trials.settings().noticesEnabled()) return false;
        return remind(tenantId);
    }

    private boolean remind(UUID tenantId) {
        BillingTrials.Trial t = trials.barTrial(tenantId);
        if (t == null) return false;
        LocalDate today = BillingLaunch.today(clock);
        long daysLeft = t.daysLeft(today);
        Integer threshold = threshold(daysLeft);
        if (threshold == null) return false;
        ObjectNode payload = JSON.createObjectNode();
        payload.put("paid_start_date", t.paidStartDate().toString());
        payload.put("last_day", t.lastDay().toString());
        payload.put("days_left", daysLeft);
        payload.put("threshold", threshold);
        return notices.queue(tenantId, "trial_reminder", "T" + threshold + ":" + t.paidStartDate(), mode(), payload)
            != null;
    }

    private String mode() {
        KashierProvider k = kashier.getIfAvailable();
        if (k == null || !k.available()) return "live";
        return k.config().mode().name().toLowerCase(Locale.ROOT);
    }
}
