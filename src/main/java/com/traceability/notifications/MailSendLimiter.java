package com.traceability.notifications;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * App-side spacing for outbound mail: at most {@code traced.mail.billing-per-second} sends per second (default 2,
 * Resend's account-wide rate), shared by every caller that takes a slot. Today: all billing mail — owner notices
 * ({@code BillingNoticeSender}), receipts ({@code BillingReceiptSender}) and billing ops alerts
 * ({@code BillingRenewalAlerter}). In-memory, per JVM (one app container in prod). Blocks the caller until its slot;
 * never throws.
 */
@Component
public class MailSendLimiter {

    private final long spacingNanos;
    private long nextSlot = 0;

    public MailSendLimiter(@Value("${traced.mail.billing-per-second:2}") int perSecond) {
        this.spacingNanos = perSecond <= 0 ? 0 : 1_000_000_000L / perSecond;
    }

    /** Waits for the next free slot. */
    public void acquire() {
        if (spacingNanos == 0) return;
        long wait;
        synchronized (this) {
            long now = System.nanoTime();
            long slot = Math.max(now, nextSlot);
            nextSlot = slot + spacingNanos;
            wait = slot - now;
        }
        if (wait <= 0) return;
        try {
            Thread.sleep(wait / 1_000_000L, (int) (wait % 1_000_000L));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
