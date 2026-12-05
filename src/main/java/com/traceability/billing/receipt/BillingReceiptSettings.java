package com.traceability.billing.receipt;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Kashier S5b — receipt settings.
 * <ul>
 *   <li>{@code TRACED_RECEIPT_VAT_NOTE} / {@code TRACED_RECEIPT_VAT_NOTE_AR}: the line under the amount ("incl. VAT" /
 *       "شاملة ضريبة القيمة المضافة" by default). Empty = that language's line is hidden; an empty English note hides
 *       the line in BOTH languages (one switch to turn it off until the accountant answers). Changed without a
 *       deploy: an env change + container recreate.</li>
 *   <li>Send retries: a definite failure is re-sent by the sweep after {@code retry-after × attempts}, at most
 *       {@code max-attempts} sends; 'sending' older than {@code stuck-after} → 'unknown' (never re-sent).</li>
 *   <li>{@code missing-after}: a succeeded attempt with no receipt is issued one by the sweep only after this long
 *       (the settle itself normally issues it).</li>
 * </ul>
 */
@Component
public class BillingReceiptSettings {

    private final String vatNoteEn;
    private final String vatNoteAr;
    private final int maxAttempts;
    private final Duration retryAfter;
    private final Duration stuckAfter;
    private final Duration queuedAfter;
    private final Duration missingAfter;

    public BillingReceiptSettings(
            @Value("${traced.billing.receipts.vat-note-en:incl. VAT}") String vatNoteEn,
            @Value("${traced.billing.receipts.vat-note-ar:شاملة ضريبة القيمة المضافة}") String vatNoteAr,
            @Value("${traced.billing.receipts.max-attempts:11}") int maxAttempts,
            @Value("${traced.billing.receipts.retry-after-seconds:600}") long retryAfterSeconds,
            @Value("${traced.billing.receipts.stuck-after-seconds:900}") long stuckAfterSeconds,
            @Value("${traced.billing.receipts.queued-after-seconds:120}") long queuedAfterSeconds,
            @Value("${traced.billing.receipts.missing-after-seconds:120}") long missingAfterSeconds) {
        this.vatNoteEn = vatNoteEn == null ? "" : vatNoteEn.trim();
        this.vatNoteAr = vatNoteAr == null ? "" : vatNoteAr.trim();
        this.maxAttempts = Math.max(1, maxAttempts);
        this.retryAfter = Duration.ofSeconds(Math.max(0, retryAfterSeconds));
        this.stuckAfter = Duration.ofSeconds(Math.max(0, stuckAfterSeconds));
        this.queuedAfter = Duration.ofSeconds(Math.max(0, queuedAfterSeconds));
        this.missingAfter = Duration.ofSeconds(Math.max(0, missingAfterSeconds));
    }

    /** The English VAT line, or "" when hidden. */
    public String vatNoteEn() {
        return vatNoteEn;
    }

    /** The Arabic VAT line, or "" when hidden (also hidden whenever the English one is). */
    public String vatNoteAr() {
        return vatNoteEn.isEmpty() ? "" : vatNoteAr;
    }

    public int maxAttempts() {
        return maxAttempts;
    }

    public Duration retryAfter() {
        return retryAfter;
    }

    public Duration stuckAfter() {
        return stuckAfter;
    }

    public Duration queuedAfter() {
        return queuedAfter;
    }

    public Duration missingAfter() {
        return missingAfter;
    }

    // Resend backoff (2026-12-05): the wait before resend n is retry-after × 2^(attempts − 1), at most retry-cap, and
    // at least quota-retry after a quota refusal. Defaults (10 min, 12 h, 1 h, 11 attempts) span ~57 h.
    // Field-injected so the constructor (used directly by tests) stays as is.
    @Value("${traced.billing.receipts.retry-cap-seconds:43200}")
    private long retryCapSeconds = 43200;
    @Value("${traced.billing.receipts.quota-retry-seconds:3600}")
    private long quotaRetrySeconds = 3600;

    public Duration retryCap() {
        return Duration.ofSeconds(Math.max(0, retryCapSeconds));
    }

    public Duration quotaRetry() {
        return Duration.ofSeconds(Math.max(0, quotaRetrySeconds));
    }
}
