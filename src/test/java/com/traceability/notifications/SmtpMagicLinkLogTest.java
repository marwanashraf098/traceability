package com.traceability.notifications;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mail.javamail.JavaMailSenderImpl;

import static org.assertj.core.api.Assertions.assertThat;

/** S0 (2026-11-30) — sendMagicLink never logs the link, its token or the email address. */
class SmtpMagicLinkLogTest {

    @Test
    void l1_magicLink_logLine_hasNoUrlTokenOrAddress() {
        String token = "tok-SECRET-9f8e7d6c5b4a";
        String email = "someone@example.test";
        Logger logger = (Logger) LoggerFactory.getLogger(SmtpEmailGateway.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            new SmtpEmailGateway(new JavaMailSenderImpl())
                .sendMagicLink(email, "https://app.tracedtech.com/auth/magic?token=" + token);
        } finally {
            logger.detachAppender(appender);
        }
        assertThat(appender.list).hasSize(1);
        String line = appender.list.get(0).getFormattedMessage();
        assertThat(line).isEqualTo("magic link email requested");
        assertThat(line).doesNotContain("http").doesNotContain(token).doesNotContain(email);
    }
}
