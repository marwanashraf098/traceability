package com.traceability.notifications;

import org.junit.jupiter.api.Test;
import org.springframework.mail.MailSendException;

import java.net.SocketTimeoutException;
import java.util.concurrent.ExecutionException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 2026-12-05 — Resend's free-plan daily quota was reached on prod and every billing email failed with
 * last_send_error = "RuntimeException": no reason, and the retries ran out in under two hours. Resend is used over
 * SMTP, so the reason is the SMTP reply code + Resend's words. These pin the classification and the sanitizing.
 *
 * Revert check: classify without the "quota" rule → q1 red (kind RATE_LIMITED / REFUSED).
 */
class EmailSendExceptionTest {

    /** An SMTP reply exception the way Angus Mail throws it: the reply code from getReturnCode(). */
    static class FakeSmtpReply extends RuntimeException {
        final int code;
        FakeSmtpReply(int code, String msg) {
            super(msg);
            this.code = code;
        }
        public int getReturnCode() { return code; }
    }

    static RuntimeException springWrapped(Throwable cause) {
        return new MailSendException("Failed messages: " + cause, cause);
    }

    @Test
    void q1_dailyQuota_isQuota_withCodeAndResendWords() {
        EmailSendException e = EmailSendException.classify(springWrapped(new FakeSmtpReply(550,
                "550 5.7.1 daily_quota_exceeded: You have reached your daily email sending quota. owner@shop.example")));
        assertThat(e.kind()).isEqualTo(EmailSendException.Kind.QUOTA);
        assertThat(e.smtpCode()).isEqualTo(550);
        assertThat(e.reason()).startsWith("quota smtp 550: ").contains("daily_quota_exceeded")
                .doesNotContain("owner@shop.example").doesNotContain("@");
        assertThat(EmailSendException.isQuota(e)).isTrue();
        assertThat(EmailSendException.isQuota(new ExecutionException(e))).isTrue();
    }

    @Test
    void q2_rateLimit_421_isRateLimited() {
        EmailSendException e = EmailSendException.classify(springWrapped(new FakeSmtpReply(421,
                "421 4.7.0 rate_limit_exceeded Too many requests")));
        assertThat(e.kind()).isEqualTo(EmailSendException.Kind.RATE_LIMITED);
        assertThat(e.reason()).startsWith("rate_limited smtp 421: ");
        // a bare 4xx without the words is also "try later"
        assertThat(EmailSendException.classify(new FakeSmtpReply(451, "451 temporary local problem")).kind())
                .isEqualTo(EmailSendException.Kind.RATE_LIMITED);
    }

    @Test
    void q3_5xx_refused_codeFromTheMessageText() {
        EmailSendException e = EmailSendException.classify(springWrapped(
                new RuntimeException("554 5.0.0 Message rejected")));
        assertThat(e.kind()).isEqualTo(EmailSendException.Kind.REFUSED);
        assertThat(e.smtpCode()).isEqualTo(554);
    }

    @Test
    void q4_connection_timeout() {
        EmailSendException e = EmailSendException.classify(springWrapped(
                new RuntimeException("Couldn't connect", new SocketTimeoutException("connect timed out"))));
        assertThat(e.kind()).isEqualTo(EmailSendException.Kind.CONNECTION);
        assertThat(e.reason()).startsWith("connection: ");
    }

    @Test
    void q5_neverAKey_neverAnAddress_atMost200() {
        String key = "re_AbCdEf123456_SecretResendKeyValue";
        EmailSendException e = EmailSendException.classify(new FakeSmtpReply(535,
                "535 Authentication failed for key " + key + " user resend to x@y.z " + "padding ".repeat(60)));
        assertThat(e.reason()).doesNotContain(key).doesNotContain("re_AbCd").doesNotContain("x@y.z");
        assertThat(e.reason().length()).isLessThanOrEqualTo(200);
        assertThat(e.getMessage()).doesNotContain(key).doesNotContain("x@y.z");
    }

    @Test
    void q6_describe_keepsTheClassNameForAnythingElse() {
        assertThat(EmailSendException.describe(new RuntimeException("smtp down"))).isEqualTo("RuntimeException");
        EmailSendException e = EmailSendException.classify(new FakeSmtpReply(550, "550 monthly_quota_exceeded"));
        assertThat(EmailSendException.describe(new ExecutionException(e))).isEqualTo(e.reason());
        assertThat(EmailSendException.isQuota(new RuntimeException("quota"))).isFalse();
    }
}
