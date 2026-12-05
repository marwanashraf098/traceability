package com.traceability.billing.renewal;

import com.traceability.billing.BillingLaunch;
import com.traceability.notifications.EmailGateway;
import com.traceability.notifications.EmailSendException;
import com.traceability.notifications.MailSendLimiter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Kashier S5 — operator email for renewals that need a person (needs_review, a rejected request, a paid renewal that
 * could not advance its subscription) and the daily needs-review reminder. Recipients:
 * {@code TRACED_BILLING_ALERT_EMAILS}, else {@code TRACED_WATCHDOG_ALERT_EMAILS}. The message carries tenant / attempt
 * ids, reasons and codes only — never a token, agreement id, key or Kashier body. Each send runs on its own virtual
 * thread, waited for at most 30 s (the MainReconcileAlerter pattern). Never called inside a DB transaction.
 *
 * <p>Every send takes a {@link MailSendLimiter} slot (shared with owner notices and receipts). A failed alert email is
 * only logged — the alerter never alerts about itself, so a Resend outage or quota can't make it loop.
 * {@link #quotaExceeded} sends at most ONE "Resend quota reached" alert per Cairo day (in memory).
 */
@Component
public class BillingRenewalAlerter {

    private static final Logger log = LoggerFactory.getLogger(BillingRenewalAlerter.class);
    private static final ExecutorService SENDER = Executors.newVirtualThreadPerTaskExecutor();
    private static final long SEND_TIMEOUT_MS = 30_000;

    private final EmailGateway email;
    private final MailSendLimiter limiter;
    private final List<String> recipients;
    private LocalDate quotaAlertedOn;
    private Clock clock = Clock.systemUTC();

    public BillingRenewalAlerter(EmailGateway email, MailSendLimiter limiter,
                                 @Value("${traced.billing.alert-emails:${traced.watchdog.alert-emails:}}") String csv) {
        this.email = email;
        this.limiter = limiter;
        this.recipients = Arrays.stream(csv == null ? new String[0] : csv.split(","))
                .map(String::trim).filter(x -> !x.isEmpty()).toList();
    }

    /** Tests only. */
    void setClock(Clock clock) {
        this.clock = clock;
    }

    /**
     * A billing email failed because Resend's sending quota is used up. At most one alert per Cairo day; the rows
     * themselves are re-sent by the sweeps (not before an hour). {@code where}: ids and the sanitized reason only.
     */
    public void quotaExceeded(String where) {
        LocalDate today = BillingLaunch.today(clock);
        synchronized (this) {
            if (today.equals(quotaAlertedOn)) {
                log.warn("Billing email: Resend quota reached again ({}) — already alerted today", where);
                return;
            }
            quotaAlertedOn = today;
        }
        alert("Email sending quota reached",
                "Resend refused a billing email because the sending quota is used up (" + where + "). Billing emails "
                        + "will be retried automatically, not more often than once an hour. Upgrade the Resend plan "
                        + "or wait for the quota to reset. This alert is sent at most once a day.");
    }

    public void alert(String subject, String text) {
        log.error("Billing renewal ALERT: {} — {}", subject, text);
        if (recipients.isEmpty()) {
            log.error("Billing renewal: no alert recipients (TRACED_BILLING_ALERT_EMAILS / TRACED_WATCHDOG_ALERT_EMAILS) "
                    + "— email not sent");
            return;
        }
        String html = "<p>" + text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\n", "<br>") + "</p>";
        for (String to : recipients) {
            try {
                CompletableFuture.runAsync(() -> {
                    limiter.acquire();
                    email.send(to, "[Traced billing] " + subject, html);
                }, SENDER).get(SEND_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                // Logged only — never another alert (no loop on a Resend outage / quota).
                log.error("Billing renewal: alert email failed: {}", EmailSendException.describe(e));
            }
        }
    }
}
