package com.traceability.billing.recovery;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.billing.renewal.BillingRenewalAlerter;
import com.traceability.notifications.EmailGateway;
import com.traceability.notifications.EmailSendException;
import com.traceability.notifications.MailSendLimiter;
import com.traceability.tenancy.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Kashier S6a — sends ONE owner notice, at most once (the S5b receipt pattern). The ONLY writer of
 * {@code billing_notices}' send columns.
 * <ol>
 *   <li>Claim (committed): {@code send_status → 'sending'} only FROM 'queued' / 'failed' with attempts left. 0 rows →
 *       nothing is sent. The recipients are read in the same transaction: EVERY active owner with an email (approved:
 *       decline / downgrade / limit notices go to all owners; receipts stay with the oldest owner).</li>
 *   <li>No transaction: render ({@link BillingNoticeEmail}, the payload only) and send to each owner.</li>
 *   <li>At least one owner got it → 'sent' (recipients = how many). Every send threw → 'failed'; the sweep re-sends at
 *       most {@code max-attempts} times (the last alerts operators). A crash between the claim and the result leaves
 *       'sending' → the sweep marks it 'unknown' and alerts; it is NEVER re-sent.</li>
 * </ol>
 * {@code last_send_error} = {@link EmailSendException#describe} (the SMTP reply code + Resend's words, sanitized, cut to the
 * column's 100 characters). Every send takes a {@link MailSendLimiter} slot; a quota refusal also tells
 * {@link BillingRenewalAlerter#quotaExceeded} (at most one ops alert a day).
 */
@Component
public class BillingNoticeSender {

    private static final Logger log = LoggerFactory.getLogger(BillingNoticeSender.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    public enum Outcome { SENT, FAILED, NOT_CLAIMED }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final EmailGateway email;
    private final BillingRecoverySettings settings;
    private final BillingRenewalAlerter alerter;
    private final MailSendLimiter limiter;
    private final String billingUrl;
    private Clock clock = Clock.systemUTC();

    public BillingNoticeSender(JdbcTemplate jdbc, PlatformTransactionManager txm, EmailGateway email,
                               BillingRecoverySettings settings, BillingRenewalAlerter alerter,
                               MailSendLimiter limiter, @Value("${shopify.app-url:}") String appUrl) {
        this.limiter = limiter;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txm);
        this.email = email;
        this.settings = settings;
        this.alerter = alerter;
        this.billingUrl = appUrl == null || appUrl.isBlank() ? null : appUrl.replaceAll("/+$", "") + "/settings?tab=billing";
    }

    /** Tests only. */
    void setClock(Clock clock) {
        this.clock = clock;
    }

    record Claimed(UUID id, UUID tenantId, String kind, String mode, String payload, int attempts, List<String> to) {}

    public Outcome send(UUID tenantId, UUID noticeId) {
        Claimed c = TenantContext.runAs(tenantId, () -> tx.execute(s -> claim(tenantId, noticeId)));
        if (c == null) return Outcome.NOT_CLAIMED;
        if (c.to().isEmpty()) return failed(c, "no_owner_email");
        BillingNoticeEmail.Rendered m;
        try {
            JsonNode payload = JSON.readTree(c.payload());
            m = BillingNoticeEmail.render(c.kind(), payload, "test".equals(c.mode()), clock.instant(), billingUrl);
        } catch (Exception e) {
            return failed(c, "render_" + e.getClass().getSimpleName());
        }
        int sent = 0;
        String lastError = null;
        boolean quota = false;
        for (String to : c.to()) {
            try {
                limiter.acquire();
                email.send(to, m.subject(), m.html());
                sent++;
            } catch (RuntimeException e) {
                lastError = EmailSendException.describe(e);
                quota |= EmailSendException.isQuota(e);
            }
        }
        if (sent == 0) {
            Outcome o = failed(c, lastError);
            if (quota) alerter.quotaExceeded("tenant " + tenantId + ", notice " + noticeId + " (" + c.kind() + ")");
            return o;
        }
        int recipients = sent;
        TenantContext.runAs(tenantId, () -> tx.execute(s -> jdbc.update("""
                UPDATE billing_notices SET send_status = 'sent', sent_at = now(), recipients = ?, last_send_error = NULL
                 WHERE id = ? AND send_status = 'sending'
                """, recipients, noticeId)));
        if (sent < c.to().size()) {
            log.warn("billing notice sent to {} of {} owners tenant={} notice={} kind={} error={}", sent, c.to().size(),
                    tenantId, noticeId, c.kind(), lastError);
        } else {
            log.info("billing notice sent tenant={} notice={} kind={} recipients={}", tenantId, noticeId, c.kind(), sent);
        }
        return Outcome.SENT;
    }

    private Claimed claim(UUID tenantId, UUID noticeId) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                UPDATE billing_notices SET send_status = 'sending', send_started_at = now(),
                       send_attempts = send_attempts + 1
                 WHERE id = ? AND tenant_id = ? AND send_status IN ('queued', 'failed') AND send_attempts < ?
                RETURNING id, kind, mode, payload::text AS payload, send_attempts
                """, noticeId, tenantId, settings.noticeMaxAttempts());
        if (rows.isEmpty()) return null;
        Map<String, Object> r = rows.get(0);
        List<String> owners = jdbc.queryForList("""
                SELECT email FROM users
                 WHERE tenant_id = ? AND role = 'owner' AND active = true AND email IS NOT NULL AND email <> ''
                 ORDER BY created_at, id
                """, String.class, tenantId);
        return new Claimed(noticeId, tenantId, (String) r.get("kind"), (String) r.get("mode"), (String) r.get("payload"),
                ((Number) r.get("send_attempts")).intValue(), owners);
    }

    private Outcome failed(Claimed c, String error) {
        int max = 100;   // billing_notices.last_send_error CHECK (≤ 100, V264); receipts allow 200
        String e = error == null ? "unknown" : (error.length() > max ? error.substring(0, max) : error);
        TenantContext.runAs(c.tenantId(), () -> tx.execute(s -> jdbc.update("""
                UPDATE billing_notices SET send_status = 'failed', last_send_error = ?
                 WHERE id = ? AND send_status = 'sending'
                """, e, c.id())));
        log.warn("billing notice send failed tenant={} notice={} kind={} attempt={} error={}", c.tenantId(), c.id(),
                c.kind(), c.attempts(), e);
        if (c.attempts() >= settings.noticeMaxAttempts()) {
            alerter.alert("Owner billing email not sent",
                    "tenant " + c.tenantId() + ", notice " + c.id() + " (" + c.kind() + "): the email failed "
                            + c.attempts() + " times (last error " + e + "). It will not be tried again.");
        }
        return Outcome.FAILED;
    }
}
