package com.traceability.billing.renewal;

import com.traceability.notifications.EmailGateway;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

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
 */
@Component
public class BillingRenewalAlerter {

    private static final Logger log = LoggerFactory.getLogger(BillingRenewalAlerter.class);
    private static final ExecutorService SENDER = Executors.newVirtualThreadPerTaskExecutor();
    private static final long SEND_TIMEOUT_MS = 30_000;

    private final EmailGateway email;
    private final List<String> recipients;

    public BillingRenewalAlerter(EmailGateway email,
                                 @Value("${traced.billing.alert-emails:${traced.watchdog.alert-emails:}}") String csv) {
        this.email = email;
        this.recipients = Arrays.stream(csv == null ? new String[0] : csv.split(","))
                .map(String::trim).filter(x -> !x.isEmpty()).toList();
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
                CompletableFuture.runAsync(() -> email.send(to, "[Traced billing] " + subject, html), SENDER)
                        .get(SEND_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                log.error("Billing renewal: alert email failed: {}", e.getClass().getSimpleName());
            }
        }
    }
}
