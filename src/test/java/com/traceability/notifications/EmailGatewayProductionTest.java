package com.traceability.notifications;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * S0 (2026-11-29) — the log-only email gateway writes sign-in links and reset codes to the log, so
 * TRACED_ENVIRONMENT=production refuses to start with it; local still falls back to it.
 */
class EmailGatewayProductionTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
        .withBean(JavaMailSender.class, JavaMailSenderImpl::new)
        .withUserConfiguration(SmtpEmailGateway.class, EmailGatewayConfig.class);

    @Test
    void m1_production_noMailHost_refusesToStart() {
        runner.withPropertyValues("traced.environment=production")
            .run(ctx -> {
                assertThat(ctx).hasFailed();
                assertThat(ctx.getStartupFailure())
                    .rootCause()
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("mail is not configured (SPRING_MAIL_HOST is not set)");
            });
    }

    @Test
    void m2_production_withMailHost_startsOnSmtp() {
        runner.withPropertyValues("traced.environment=production", "spring.mail.host=smtp.example.test")
            .run(ctx -> {
                assertThat(ctx).hasNotFailed();
                assertThat(ctx).getBean(EmailGateway.class).isInstanceOf(SmtpEmailGateway.class);
            });
    }

    @Test
    void m3_local_noMailHost_startsOnLoggingGateway() {
        runner.run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx).getBean(EmailGateway.class).isInstanceOf(LoggingEmailGateway.class);
        });
        runner.withPropertyValues("traced.environment=local").run(ctx ->
            assertThat(ctx).getBean(EmailGateway.class).isInstanceOf(LoggingEmailGateway.class));
    }
}
