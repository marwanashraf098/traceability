package com.traceability.admin.actions;

import com.traceability.admin.AdminDb;
import com.traceability.admin.AdminMailer;
import com.traceability.notifications.EmailSendException;
import com.traceability.notifications.MailSendLimiter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Super admin A4a — after every executed or failed action, ONE e-mail to every active founder (the A3 alert rules:
 * per-founder {@code notice_sent_to}, recorded only after the gateway returned; the limiter before every send; a failed
 * send is retried by {@link ActionNoticesJob} every 2 minutes; the notice completes once every active founder has it).
 * The mail carries kind, status, run and tenant ids, counts and codes — never a merchant name, contact or shop.
 */
@Component
public class ActionNotices {

    private static final Logger log = LoggerFactory.getLogger(ActionNotices.class);

    private final AdminDb db;
    private final AdminMailer mailer;
    private final MailSendLimiter limiter;
    private final ExecutorService nudger = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "admin-action-notices");
        t.setDaemon(true);
        return t;
    });

    public ActionNotices(AdminDb db, AdminMailer mailer, MailSendLimiter limiter) {
        this.db = db;
        this.mailer = mailer;
        this.limiter = limiter;
    }

    /** Delivers in the background right after a run ended (the job is the safety net). */
    public void nudge() {
        nudger.execute(() -> {
            try {
                deliver();
            } catch (RuntimeException e) {
                log.warn("admin action notices: nudge failed ({})", e.getClass().getSimpleName());
            }
        });
    }

    private record Founder(UUID id, String email) {}

    private record Pending(UUID id, String kind, String status, UUID tenantId, String error, String resultText,
                           java.sql.Timestamp since, Set<UUID> sentTo) {}

    /** Sends every pending notice. Never throws. Returns the number of e-mails delivered. */
    public synchronized int deliver() {
        if (!db.settings().enabled()) return 0;
        List<Founder> founders;
        List<Pending> pending;
        try {
            founders = db.jdbc().query("SELECT id, email FROM admin_users WHERE disabled_at IS NULL ORDER BY created_at",
                    (rs, i) -> new Founder((UUID) rs.getObject("id"), rs.getString("email")));
            pending = db.jdbc().query("""
                    SELECT id, kind, status, tenant_id, error, result::text AS result_t, notice_since, notice_sent_to
                      FROM admin_action_runs WHERE notice_pending ORDER BY notice_since, id""", (rs, i) -> {
                java.sql.Array arr = rs.getArray("notice_sent_to");
                Set<UUID> sent = new HashSet<>();
                if (arr != null) for (Object o : (Object[]) arr.getArray()) sent.add((UUID) o);
                return new Pending((UUID) rs.getObject("id"), rs.getString("kind"), rs.getString("status"),
                        (UUID) rs.getObject("tenant_id"), rs.getString("error"), rs.getString("result_t"),
                        rs.getTimestamp("notice_since"), sent);
            });
        } catch (RuntimeException e) {
            log.warn("admin action notices: unreadable ({})", e.getClass().getSimpleName());
            return 0;
        }
        if (pending.isEmpty() || founders.isEmpty()) return 0;
        int delivered = 0;
        for (Pending p : pending) {
            Mail m = mail(p.kind(), p.status(), p.id(), p.tenantId(), p.error(), AdminActionRuns.map(p.resultText()));
            for (Founder f : founders) {
                if (p.sentTo().contains(f.id())) continue;
                try {
                    limiter.acquire();
                    mailer.sendActionNow(f.email(), m.subject(), m.lines());
                } catch (RuntimeException e) {
                    log.warn("admin action notice not sent run={} admin={} ({}) — retried next run", p.id(), f.id(),
                            EmailSendException.describe(e));
                    continue;
                }
                delivered++;
                try {
                    db.jdbc().update("UPDATE admin_action_runs SET notice_sent_to = array_append(notice_sent_to, ?) "
                            + "WHERE id = ? AND notice_pending AND notice_since = ? AND NOT (? = ANY (notice_sent_to))",
                            f.id(), p.id(), p.since(), f.id());
                } catch (RuntimeException e) {
                    log.warn("admin action notices: sent but not recorded run={} ({})", p.id(), e.getClass().getSimpleName());
                }
            }
        }
        try {
            db.jdbc().update("""
                    UPDATE admin_action_runs SET notice_pending = false
                     WHERE notice_pending AND ARRAY(SELECT id FROM admin_users WHERE disabled_at IS NULL) <@ notice_sent_to""");
        } catch (RuntimeException e) {
            log.warn("admin action notices: completing failed ({})", e.getClass().getSimpleName());
        }
        return delivered;
    }

    record Mail(String subject, List<String> lines) {}

    /** A5b — the subscription fields a billing run's e-mail may show: codes, dates, numbers, booleans only. */
    static final List<String> BILLING_FIELDS = List.of("state", "mode", "planCode", "interval", "currentPeriodEnd",
            "trialEndsAt", "trialExtensionDays", "cancelAtPeriodEnd", "cancelSource", "scheduledPlanCode",
            "scheduledInterval", "nextPeriodStatus");
    private static final java.util.regex.Pattern SAFE_VALUE =
            java.util.regex.Pattern.compile("[a-z_]{1,32}|\\d{4}-\\d{2}-\\d{2}T[0-9:.]+Z|-?\\d{1,9}|true|false");

    /** Outcome, refusal code and before → after of the allow-listed fields; anything else (or unsafe-looking) dropped. */
    static void billingLines(Map<String, Object> result, List<String> lines) {
        Object outcome = result.get("outcome");
        if (outcome != null && SAFE_VALUE.matcher(outcome.toString()).matches()) lines.add("Outcome: " + outcome);
        if (result.get("refusal") instanceof Map<?, ?> ref && ref.get("code") != null
                && ref.get("code").toString().matches("[A-Z0-9_]{1,40}")) {
            lines.add("Refused: " + ref.get("code"));
        }
        Map<?, ?> before = result.get("before") instanceof Map<?, ?> b ? b : Map.of();
        Map<?, ?> after = result.get("after") instanceof Map<?, ?> a ? a : Map.of();
        for (String f : BILLING_FIELDS) {
            String b = safe(before.get(f));
            String a = safe(after.get(f));
            if (b == null && a == null) continue;
            if (java.util.Objects.equals(a, b)) lines.add(f + ": " + a);
            else lines.add(f + ": " + (b == null ? "—" : b) + " → " + (a == null ? "—" : a));
        }
    }

    private static String safe(Object v) {
        if (v == null) return null;
        String s = v.toString();
        return SAFE_VALUE.matcher(s).matches() ? s : null;
    }

    /** The whole content of a notice — ids, counts and codes only (ActionNoticesPiiTest). */
    static Mail mail(String kind, String status, UUID runId, UUID tenantId, String error, Map<String, Object> result) {
        String label = ActionKind.fromWire(kind).map(k -> k.label).orElse(kind);
        String word = "done".equals(status) ? "Done" : "Failed";
        List<String> lines = new ArrayList<>();
        lines.add("Action: " + label);
        lines.add("Status: " + word);
        lines.add("Run: " + runId);
        lines.add("Merchant id: " + tenantId);
        if (error != null) lines.add("Code: " + error + " (nothing changed — rolled back)");
        Map<String, Object> keep = new LinkedHashMap<>();
        for (String k : List.of("total_rows", "backup_rows", "sessions_revoked", "users_deactivated",
                "phone_pairings_revoked", "courier_accounts_disconnected", "elapsed_ms")) {
            Object v = result.get(k);
            if (v instanceof Number) keep.put(k, v);
        }
        for (var e : keep.entrySet()) lines.add(e.getKey().replace('_', ' ') + ": " + e.getValue());
        if (result != null && ActionKind.fromWire(kind).map(k -> k.billing).orElse(false)) billingLines(result, lines);
        return new Mail(word + " — " + label + " — run " + runId.toString().substring(0, 8), lines);
    }
}
