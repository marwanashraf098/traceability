package com.traceability.notifications;

import com.traceability.security.TracedEnvironmentPostProcessor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

@Configuration
class EmailGatewayConfig {

    /**
     * The log-only fallback, created only when no SMTP gateway exists (no spring.mail.host). It writes
     * every email — magic links, password-reset codes — to the log, so TRACED_ENVIRONMENT=production
     * refuses to start with it (S0, 2026-11-29): mail must be configured there.
     */
    @Bean
    @ConditionalOnMissingBean(EmailGateway.class)
    public EmailGateway loggingEmailGateway(Environment env) {
        if (TracedEnvironmentPostProcessor.isProduction(env)) {
            throw new IllegalStateException("TRACED_ENVIRONMENT=production — refusing to start: mail is not "
                    + "configured (SPRING_MAIL_HOST is not set); the log-only email gateway would write "
                    + "sign-in links and reset codes to the log");
        }
        return new LoggingEmailGateway();
    }
}
