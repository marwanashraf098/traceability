package com.traceability.admin;

import com.traceability.notifications.EmailGateway;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.util.HtmlUtils;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Security emails to EVERY active admin (lockout, passkey added / removed, sign-in from a new passkey or browser).
 * Sent on one background thread after the caller's writes committed, so a slow SMTP server never holds a sign-in.
 * A message names what happened, when and from which IP — never a token, link, password or passkey material.
 * Enrollment links are NEVER emailed (they are printed by the CLI only).
 */
@Component
public class AdminMailer {

    private static final Logger log = LoggerFactory.getLogger(AdminMailer.class);
    private static final DateTimeFormatter WHEN =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'Cairo'").withZone(ZoneId.of("Africa/Cairo"));

    private final AdminDb db;
    private final EmailGateway email;
    private final ExecutorService sender = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "admin-mailer");
        t.setDaemon(true);
        return t;
    });

    public AdminMailer(AdminDb db, EmailGateway email) {
        this.db = db;
        this.email = email;
    }

    /** {@code lines}: plain text, escaped here. Call AFTER the related writes committed. */
    public void notifyAllAdmins(String subject, List<String> lines) {
        List<String> to;
        try {
            to = db.jdbc().queryForList(
                    "SELECT email FROM admin_users WHERE disabled_at IS NULL ORDER BY created_at", String.class);
        } catch (RuntimeException e) {
            log.warn("admin security email not sent: recipients unreadable ({})", e.getClass().getSimpleName());
            return;
        }
        StringBuilder body = new StringBuilder("<p>Traced admin security notice.</p><ul>");
        for (String l : lines) body.append("<li>").append(HtmlUtils.htmlEscape(l)).append("</li>");
        body.append("<li>Time: ").append(WHEN.format(ZonedDateTime.now())).append("</li></ul>")
            .append("<p>If this wasn't you or another founder, revoke sessions and passkeys in the admin panel.</p>");
        String html = body.toString();
        String fullSubject = "[Traced admin] " + subject;
        for (String addr : to) {
            sender.execute(() -> {
                try {
                    email.send(addr, fullSubject, html);
                } catch (RuntimeException e) {
                    log.warn("admin security email failed ({})", e.getClass().getSimpleName());
                }
            });
        }
    }

    @PreDestroy
    void close() {
        sender.shutdown();
    }
}
