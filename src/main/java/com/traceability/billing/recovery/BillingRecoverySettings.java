package com.traceability.billing.recovery;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Kashier S6a — failed-payment switches. Every one defaults OFF / dry run:
 * <ul>
 *   <li>{@code TRACED_BILLING_PAY_NOW_ENABLED} (false) — the owner's "Pay now" (saved card) and "Use another card"
 *       endpoints, the past_due panel / bar. Off → the endpoints answer 404 and nothing is shown.</li>
 *   <li>{@code TRACED_BILLING_DOWNGRADE_ENABLED} (false) — the 03:00 Cairo move to Free (+ hourly catch-up).</li>
 *   <li>{@code TRACED_BILLING_DOWNGRADE_DRY_RUN} (TRUE) — while on, the downgrade only logs
 *       {@code would downgrade tenant=…}; nothing is written.</li>
 *   <li>{@code TRACED_BILLING_NOTICES_ENABLED} (false) — owner emails (payment failed, moved to Free, card expiring).
 *       Off → no notice row is created (so turning it on later never sends old news).</li>
 * </ul>
 */
@Component
public class BillingRecoverySettings {

    private volatile boolean payNowEnabled;
    private volatile boolean downgradeEnabled;
    private volatile boolean downgradeDryRun;
    private volatile boolean noticesEnabled;
    private final int payNowDailyCap;
    private final Duration downgradeMinGrace;
    private final int tokenDeleteMaxAttempts;
    private final int noticeMaxAttempts;
    private final Duration noticeStuckAfter;
    private final Duration noticeRetryAfter;
    private final int cardExpiryNoticeDays;

    public BillingRecoverySettings(
            @Value("${traced.billing.pay-now.enabled:false}") boolean payNowEnabled,
            @Value("${traced.billing.downgrade.enabled:false}") boolean downgradeEnabled,
            @Value("${traced.billing.downgrade.dry-run:true}") boolean downgradeDryRun,
            @Value("${traced.billing.notices.enabled:false}") boolean noticesEnabled,
            @Value("${traced.billing.pay-now.daily-cap:3}") int payNowDailyCap,
            @Value("${traced.billing.downgrade.min-grace-hours:6}") long downgradeMinGraceHours,
            @Value("${traced.billing.token-delete.max-attempts:5}") int tokenDeleteMaxAttempts,
            @Value("${traced.billing.notices.max-attempts:11}") int noticeMaxAttempts,
            @Value("${traced.billing.notices.stuck-after-seconds:900}") long noticeStuckSeconds,
            @Value("${traced.billing.notices.retry-after-seconds:600}") long noticeRetrySeconds,
            @Value("${traced.billing.notices.card-expiry-days:30}") int cardExpiryNoticeDays) {
        if (payNowDailyCap < 1) throw new IllegalArgumentException("traced.billing.pay-now.daily-cap must be >= 1");
        if (downgradeMinGraceHours < 0 || downgradeMinGraceHours > 72) {
            throw new IllegalArgumentException("traced.billing.downgrade.min-grace-hours must be 0..72");
        }
        this.payNowEnabled = payNowEnabled;
        this.downgradeEnabled = downgradeEnabled;
        this.downgradeDryRun = downgradeDryRun;
        this.noticesEnabled = noticesEnabled;
        this.payNowDailyCap = payNowDailyCap;
        this.downgradeMinGrace = Duration.ofHours(downgradeMinGraceHours);
        this.tokenDeleteMaxAttempts = tokenDeleteMaxAttempts;
        this.noticeMaxAttempts = noticeMaxAttempts;
        this.noticeStuckAfter = Duration.ofSeconds(noticeStuckSeconds);
        this.noticeRetryAfter = Duration.ofSeconds(noticeRetrySeconds);
        this.cardExpiryNoticeDays = cardExpiryNoticeDays;
    }

    public boolean payNowEnabled() { return payNowEnabled; }

    public boolean downgradeEnabled() { return downgradeEnabled; }

    public boolean downgradeDryRun() { return downgradeDryRun; }

    public boolean noticesEnabled() { return noticesEnabled; }

    /** Saved-card "Pay now" tries per declined period per Cairo day (approved: 3). */
    public int payNowDailyCap() { return payNowDailyCap; }

    /** The downgrade happens at the first 03:00 Cairo at least this long after past_due_since (approved: 6 h). */
    public Duration downgradeMinGrace() { return downgradeMinGrace; }

    public int tokenDeleteMaxAttempts() { return tokenDeleteMaxAttempts; }

    public int noticeMaxAttempts() { return noticeMaxAttempts; }

    public Duration noticeStuckAfter() { return noticeStuckAfter; }

    public Duration noticeRetryAfter() { return noticeRetryAfter; }

    // Owner-notice resend backoff (2026-12-05, after the Resend quota day): the wait before resend n is
    // retry-after × 2^(attempts − 1), at most retry-cap, and at least quota-floor after a quota refusal. With the
    // defaults (10 min, 12 h, 1 h, 11 attempts) the tries span ~57 h. Field-injected so the constructor stays as is.
    @Value("${traced.billing.notices.retry-cap-seconds:43200}")
    private long noticeRetryCapSeconds = 43200;
    @Value("${traced.billing.notices.quota-retry-seconds:3600}")
    private long noticeQuotaRetrySeconds = 3600;

    public Duration noticeRetryCap() { return Duration.ofSeconds(Math.max(0, noticeRetryCapSeconds)); }

    public Duration noticeQuotaRetry() { return Duration.ofSeconds(Math.max(0, noticeQuotaRetrySeconds)); }

    /** Tests only: flip a switch for one test (the property sets the real value). */
    void setSwitchesForTest(boolean payNow, boolean downgrade, boolean dryRun, boolean notices) {
        this.payNowEnabled = payNow;
        this.downgradeEnabled = downgrade;
        this.downgradeDryRun = dryRun;
        this.noticesEnabled = notices;
    }

    /** "Card expiring" is sent when the renewal it can't pay is at most this many days away. */
    public int cardExpiryNoticeDays() { return cardExpiryNoticeDays; }
}
