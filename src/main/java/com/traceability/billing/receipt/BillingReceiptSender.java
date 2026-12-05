package com.traceability.billing.receipt;

import com.traceability.billing.renewal.BillingRenewalAlerter;
import com.traceability.notifications.EmailGateway;
import com.traceability.notifications.EmailSendException;
import com.traceability.notifications.MailSendLimiter;
import com.traceability.tenancy.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;

/**
 * Kashier S5b — sends ONE receipt email, at most once. The ONLY writer of {@code billing_receipts}' send columns.
 *
 * <ol>
 *   <li>Claim (committed): {@code send_status → 'sending'} only FROM 'queued' / 'failed' with attempts left — the
 *       guard. 0 rows (someone else is sending it, it was sent, or it is 'unknown') → nothing is sent. The recipient
 *       is read in the same transaction: the tenant's OLDEST active owner with an email.</li>
 *   <li>No transaction: render ({@link BillingReceiptEmail}, the stored snapshot only) and send.</li>
 *   <li>Sent → 'sent'. The gateway threw (a definite failure) → 'failed' + the exception class; the sweep re-sends it
 *       later, at most {@link BillingReceiptSettings#maxAttempts} times (the last one alerts operators). A crash
 *       between the claim and the result leaves 'sending' → the sweep marks it 'unknown' and alerts; it is NEVER
 *       re-sent (one email at most).</li>
 * </ol>
 * The log carries ids, the receipt number and the error ({@link EmailSendException#describe}: the SMTP reply code +
 * Resend's words, sanitized, ≤ 200 characters) — never the body. Every send takes a {@link MailSendLimiter} slot; a
 * quota refusal also tells {@link BillingRenewalAlerter#quotaExceeded} (at most one ops alert a day).
 */
@Component
public class BillingReceiptSender {

    private static final Logger log = LoggerFactory.getLogger(BillingReceiptSender.class);

    public enum Outcome { SENT, FAILED, NOT_CLAIMED }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final EmailGateway email;
    private final BillingReceiptSettings settings;
    private final BillingRenewalAlerter alerter;
    private final MailSendLimiter limiter;

    public BillingReceiptSender(JdbcTemplate jdbc, PlatformTransactionManager txm, EmailGateway email,
                                BillingReceiptSettings settings, BillingRenewalAlerter alerter,
                                MailSendLimiter limiter) {
        this.limiter = limiter;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txm);
        this.email = email;
        this.settings = settings;
        this.alerter = alerter;
    }

    record Claimed(Receipt receipt, int attempts, String to) {}

    public Outcome send(UUID tenantId, UUID receiptId) {
        Claimed c = TenantContext.runAs(tenantId, () -> tx.execute(s -> claim(tenantId, receiptId)));
        if (c == null) return Outcome.NOT_CLAIMED;
        if (c.to() == null) return failed(c, "no_owner_email");
        try {
            BillingReceiptEmail.Rendered m = BillingReceiptEmail.render(c.receipt(), settings.vatNoteEn(),
                    settings.vatNoteAr());
            limiter.acquire();
            email.send(c.to(), m.subject(), m.html());
        } catch (RuntimeException e) {
            Outcome o = failed(c, EmailSendException.describe(e));
            if (EmailSendException.isQuota(e)) {
                alerter.quotaExceeded("tenant " + tenantId + ", receipt " + c.receipt().receiptNumber());
            }
            return o;
        }
        TenantContext.runAs(tenantId, () -> tx.execute(s -> jdbc.update("""
                UPDATE billing_receipts SET send_status = 'sent', sent_at = now(), last_send_error = NULL
                 WHERE id = ? AND send_status = 'sending'
                """, receiptId)));
        log.info("billing receipt sent tenant={} receipt={} number={} attempt={}", tenantId, receiptId,
                c.receipt().receiptNumber(), c.attempts());
        return Outcome.SENT;
    }

    private Claimed claim(UUID tenantId, UUID receiptId) {
        List<Receipt> rows = jdbc.query("UPDATE billing_receipts SET send_status = 'sending', send_started_at = now(), "
                + "send_attempts = send_attempts + 1 "
                + "WHERE id = ? AND tenant_id = ? AND send_status IN ('queued', 'failed') AND send_attempts < ? "
                + "RETURNING " + Receipt.COLUMNS, (rs, i) -> Receipt.from(rs), receiptId, tenantId,
                settings.maxAttempts());
        if (rows.isEmpty()) return null;
        Integer attempts = jdbc.queryForObject("SELECT send_attempts FROM billing_receipts WHERE id = ?", Integer.class,
                receiptId);
        List<String> owners = jdbc.queryForList("""
                SELECT email FROM users
                 WHERE tenant_id = ? AND role = 'owner' AND active = true AND email IS NOT NULL AND email <> ''
                 ORDER BY created_at, id LIMIT 1
                """, String.class, tenantId);
        return new Claimed(rows.get(0), attempts == null ? 0 : attempts, owners.isEmpty() ? null : owners.get(0));
    }

    private Outcome failed(Claimed c, String error) {
        Receipt r = c.receipt();
        TenantContext.runAs(r.tenantId(), () -> tx.execute(s -> jdbc.update("""
                UPDATE billing_receipts SET send_status = 'failed', last_send_error = ?
                 WHERE id = ? AND send_status = 'sending'
                """, error, r.id())));
        log.warn("billing receipt send failed tenant={} receipt={} number={} attempt={} error={}", r.tenantId(), r.id(),
                r.receiptNumber(), c.attempts(), error);
        if (c.attempts() >= settings.maxAttempts()) {
            alerter.alert("Receipt email not sent",
                    "tenant " + r.tenantId() + ", receipt " + r.receiptNumber() + " (" + r.id() + "): the email failed "
                            + c.attempts() + " times (last error " + error + "). It will not be tried again.");
        }
        return Outcome.FAILED;
    }
}
