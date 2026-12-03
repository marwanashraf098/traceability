package com.traceability.integrations.shopify;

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
 * Internal (Traced operators) alert for the reinstall rules (V266): a shop/redact Traced did NOT apply because the shop
 * reinstalled after the uninstall it answers. Logged at ERROR (Sentry picks ERROR logs up) and emailed to
 * {@code traced.watchdog.alert-emails}. Not the tenant exception system — the merchant can't act on it; an operator
 * decides whether the shop really left. Each send runs on its own virtual thread, waited for at most 30 s
 * (MainReconcileAlerter's pattern), so a hung SMTP server can't hold the webhook processor.
 */
@Component
public class ShopifyReinstallAlerter {

    private static final Logger log = LoggerFactory.getLogger(ShopifyReinstallAlerter.class);
    private static final ExecutorService SENDER = Executors.newVirtualThreadPerTaskExecutor();
    private static final long SEND_TIMEOUT_MS = 30_000;

    private final EmailGateway email;
    private final List<String> recipients;

    public ShopifyReinstallAlerter(EmailGateway email, @Value("${traced.watchdog.alert-emails:}") String csv) {
        this.email = email;
        this.recipients = Arrays.stream(csv == null ? new String[0] : csv.split(","))
            .map(String::trim).filter(x -> !x.isEmpty()).toList();
    }

    public void alert(String subject, String body) {
        log.error("Shopify reinstall ALERT: {} — {}", subject, body.replaceAll("<[^>]+>", " ").replaceAll("\\s+", " ").trim());
        if (recipients.isEmpty()) {
            log.error("Shopify reinstall: no alert recipients (TRACED_WATCHDOG_ALERT_EMAILS) — email not sent");
            return;
        }
        for (String to : recipients) {
            try {
                CompletableFuture.runAsync(() -> email.send(to, subject, body), SENDER).get(SEND_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                log.error("Shopify reinstall: alert email to {} failed: {}", to, e.toString());
            }
        }
    }
}
