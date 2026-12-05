package com.traceability.billing.renewal;

import com.traceability.notifications.EmailGateway;
import com.traceability.notifications.EmailSendException;
import com.traceability.notifications.MailSendLimiter;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.doAnswer;

/**
 * "Resend quota reached" goes to operators at most once per Cairo day, and an alert email that fails (Resend is the
 * same provider — it fails with the same quota) is only logged: the alerter never alerts about itself.
 *
 * Revert checks: drop the once-a-day guard → a1 red (two alerts); make a failed alert email call quotaExceeded → a2
 * red (more than one send).
 */
class BillingRenewalAlerterQuotaTest {

    static final String OPS = "ops@test.local";

    @Test
    void a1_atMostOneQuotaAlertPerCairoDay_thenAgainNextDay() {
        EmailGateway email = mock(EmailGateway.class);
        BillingRenewalAlerter alerter = new BillingRenewalAlerter(email, new MailSendLimiter(0), OPS);
        // 21:30 UTC = 23:30 Cairo on 5 Dec
        alerter.setClock(Clock.fixed(Instant.parse("2026-12-05T21:30:00Z"), ZoneOffset.UTC));
        alerter.quotaExceeded("tenant A, receipt TRC-TEST-2026-000010");
        alerter.quotaExceeded("tenant B, notice 1");
        alerter.quotaExceeded("tenant B, notice 2");
        verify(email, times(1)).send(eq(OPS), contains("Email sending quota reached"), anyString());

        // 22:30 UTC = 00:30 Cairo on 6 Dec → a new day
        alerter.setClock(Clock.fixed(Instant.parse("2026-12-05T22:30:00Z"), ZoneOffset.UTC));
        alerter.quotaExceeded("tenant A, notice 3");
        verify(email, times(2)).send(eq(OPS), contains("Email sending quota reached"), anyString());
    }

    @Test
    void a2_theAlertEmailFailsWithTheQuotaToo_loggedOnly_noLoop() {
        EmailGateway email = mock(EmailGateway.class);
        AtomicInteger sends = new AtomicInteger();
        doAnswer(inv -> {
            sends.incrementAndGet();
            throw EmailSendException.classify(new RuntimeException("550 daily_quota_exceeded"));
        }).when(email).send(anyString(), anyString(), anyString());
        BillingRenewalAlerter alerter = new BillingRenewalAlerter(email, new MailSendLimiter(0), OPS);
        alerter.setClock(Clock.fixed(Instant.parse("2026-12-05T21:30:00Z"), ZoneOffset.UTC));
        alerter.quotaExceeded("tenant A, receipt 1");
        alerter.alert("Receipt email not sent", "tenant A …");
        alerter.quotaExceeded("tenant A, receipt 2");
        assertThat(sends.get()).isEqualTo(2);   // the one quota alert + the one ordinary alert — nothing more
    }
}
