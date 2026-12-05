package com.traceability.notifications;

import jakarta.mail.internet.MimeMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Component;

/**
 * SMTP-backed gateway. Requires spring.mail.host to be set (e.g. Resend's SMTP relay).
 * SPF/DKIM and sending-domain setup are ops tasks — see PROGRESS.md human tasks.
 *
 * @ConditionalOnProperty ensures this bean only exists when mail infra is configured,
 * so the build never fails without an SMTP server.
 */
@Component
@ConditionalOnProperty("spring.mail.host")
public class SmtpEmailGateway implements EmailGateway {

    private static final Logger log = LoggerFactory.getLogger(SmtpEmailGateway.class);

    private final JavaMailSender mailSender;

    @Value("${app.email.from:no-reply@tracedtech.com}")
    private String fromAddress;

    public SmtpEmailGateway(JavaMailSender mailSender) {
        this.mailSender = mailSender;
    }

    @Override
    public void sendMagicLink(String toEmail, String magicLink) {
        // Left as a log-only stub deliberately — not rerouted through send() this pass
        // (that touches a working auth path; a separate follow-up).
        // S0 (2026-11-30): never log the link, its token or the address — SmtpMagicLinkLogTest.
        log.info("magic link email requested");
    }

    @Override
    public void send(String to, String subject, String htmlBody) {
        try {
            MimeMessage message = mailSender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(message, false, "UTF-8");
            helper.setFrom(fromAddress);
            helper.setTo(to);
            helper.setSubject(subject);
            helper.setText(htmlBody, true);
            mailSender.send(message);
            log.info("SMTP send to={} from={} subject={}", to, fromAddress, subject);
        } catch (Exception e) {
            // Classified (quota / rate limited / connection / refused) with Resend's SMTP reply, sanitized — never the
            // recipient address or a key. Still a RuntimeException for every existing caller.
            EmailSendException failure = EmailSendException.classify(e);
            log.warn("SMTP send failed: {}", failure.reason());
            throw failure;
        }
    }
}
