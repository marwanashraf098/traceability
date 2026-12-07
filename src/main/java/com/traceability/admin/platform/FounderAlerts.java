package com.traceability.admin.platform;

import com.traceability.admin.billing.BillingHealthRules;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.admin.AdminDb;
import com.traceability.admin.AdminMailer;
import com.traceability.admin.platform.HealthRules.Evaluation;
import com.traceability.admin.platform.HealthRules.Firing;
import com.traceability.notifications.EmailSendException;
import com.traceability.notifications.MailSendLimiter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Super admin A3b — founder alerts: the ONE writer of {@code admin_alert_state} (admin pool, traced_admin). Each run
 * evaluates {@link HealthRules} on a fresh {@link PlatformHealthService} read and, per (rule, tenant):
 * <ul>
 *   <li>newly firing (no open row) → row opened / re-opened, ALL active admins e-mailed;</li>
 *   <li>still firing → last_seen_at / details updated; e-mailed again once {@link HealthThresholds#RENOTIFY_EVERY}
 *       passed since the last e-mail;</li>
 *   <li>no longer firing → resolved, e-mailed once;</li>
 *   <li>unknown this run (that part of the platform couldn't be read, or that tenant's read failed) → left alone,
 *       never resolved on missing data;</li>
 *   <li>the tenant is now ignored in health checks → resolved quietly (no e-mail).</li>
 * </ul>
 * E-mails carry the rule, the merchant's name and numbers only, and are sent after the state transaction committed.
 * Kill switch {@code traced.admin.alerts.enabled} (ADMIN_ALERTS_ENABLED), default false: nothing is read or written.
 */
/**
 * Super admin A3b — founder alerts: the ONE writer of {@code admin_alert_state} (admin pool, traced_admin). Each run
 * evaluates {@link HealthRules} on a fresh {@link PlatformHealthService} read and, per (rule, tenant):
 * <ul>
 *   <li>newly firing (no open row) → row opened / re-opened with a pending 'firing' notice;</li>
 *   <li>still firing → last_seen_at / details updated; a pending 'still_firing' notice once
 *       {@link HealthThresholds#RENOTIFY_EVERY} passed since the last notice actually went out;</li>
 *   <li>no longer firing → resolved; a pending 'resolved' notice when any founder had been told it fired;</li>
 *   <li>unknown this run (that part of the platform couldn't be read, or that tenant's read failed) → left alone,
 *       never resolved on missing data;</li>
 *   <li>the tenant is now ignored in health checks → resolved quietly (no notice).</li>
 * </ul>
 *
 * <p><b>Delivery</b> ({@link #deliver}), after the state transaction committed: ONE e-mail per founder per run carrying
 * every notice that founder hasn't had yet (a burst of rules is never one e-mail per rule), each send spaced through the
 * shared {@link MailSendLimiter} (Resend's account-wide rate, shared with billing mail). A notice is recorded per founder
 * ({@code notice_sent_to}) only after the gateway returned, and is done — last_notified_at / resolve_notified_at
 * stamped, pending cleared — only once every active founder has it. A failed send (EmailSendException: rate limited,
 * quota, refused, connection — or anything else) is logged with its sanitized reason and skipped: the other founders
 * still get theirs, the notice stays pending for that founder, and the next run (2 min) retries it. Nothing is thrown.
 * E-mails carry the rule, the merchant's name and numbers only.
 *
 * <p>Kill switch {@code traced.admin.alerts.enabled} (ADMIN_ALERTS_ENABLED), default false: nothing is read or written.
 */
@Service
public class FounderAlerts {

    private static final Logger log = LoggerFactory.getLogger(FounderAlerts.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    static final UUID NO_TENANT = new UUID(0, 0);

    static final Map<String, String> RULE_TITLES = titles();

    private static Map<String, String> titles() {
        Map<String, String> m = new HashMap<>(Map.of(
                "webhook_stall", "Shopify webhooks stalled",
                "job_heartbeat_stale", "Background job server heartbeat stale",
                "failed_jobs", "Many background jobs failed",
                "connections_high", "Database connections high",
                "disconnected_store_webhooks", "Disconnected store still receiving webhooks",
                "bosta_poll_stale", "Bosta polling stale",
                "snapshot_stale", "Merchant snapshot stale"));
        m.putAll(BillingHealthRules.TITLES); // A5a
        return Map.copyOf(m);
    }

    static final Map<String, String> NOTICE_WORDS = Map.of(
            "firing", "FIRING", "still_firing", "STILL FIRING", "resolved", "RESOLVED");

    private final AdminDb db;
    private final PlatformHealthService health;
    private final AdminMailer mailer;
    private final MailSendLimiter limiter;
    private final boolean enabled;

    public FounderAlerts(AdminDb db, PlatformHealthService health, AdminMailer mailer, MailSendLimiter limiter,
                         @Value("${traced.admin.alerts.enabled:false}") boolean enabled) {
        this.db = db;
        this.health = health;
        this.mailer = mailer;
        this.limiter = limiter;
        this.enabled = enabled;
    }

    public boolean enabled() {
        return enabled && db.available();
    }

    record Mail(String subject, List<String> lines) {}

    record Open(UUID id, String rule, UUID tenantId, Instant lastNotifiedAt, String pending, boolean anyoneTold) {}

    /** One run. Returns the number of e-mails delivered (one per founder at most); -1 when switched off. */
    public int run() {
        if (!enabled()) return -1;
        long t0 = System.nanoTime();
        try {
            return runTimed();
        } finally {
            log.info("admin alerts timing run ms={}", AdminTimings.ms(t0));
        }
    }

    private int runTimed() {
        PlatformHealthService.Snapshot s = health.fresh();
        Instant now = Instant.now();
        Evaluation ev = HealthRules.evaluate(s.platform(), s.tenants(), s.snapshotState(), now)
                .plus(BillingHealthRules.evaluate(s.billing(), health.billingSettings(), now));
        Set<String> quietKeys = new HashSet<>();
        for (UUID t : s.billingQuiet()) for (String r : BillingHealthRules.TENANT_RULES) quietKeys.add(key(r, t));
        Set<UUID> ignored = new HashSet<>();
        Map<UUID, String> names = new HashMap<>();
        for (AdminTenantLoop.Tenant t : s.ignored()) {
            ignored.add(t.id());
            names.put(t.id(), t.name());
        }
        Map<UUID, String> watched = new HashMap<>();
        for (HealthRules.TenantInput t : s.tenants()) watched.put(t.tenantId(), t.name());
        names.putAll(watched);

        db.inTx(() -> {
            apply(ev, ignored, watched, now, quietKeys);
            return null;
        });
        return deliver(names);
    }

    void apply(Evaluation ev, Set<UUID> ignored, Map<UUID, String> names, Instant now) {
        apply(ev, ignored, names, now, Set.of());
    }

    /**
     * @param quietKeys (A5a) single (rule, tenant) alerts to resolve without a notice when not firing — a merchant
     *                  flagged Test account: its billing alerts close quietly, its other alerts are unchanged.
     */
    void apply(Evaluation ev, Set<UUID> ignored, Map<UUID, String> names, Instant now, Set<String> quietKeys) {
        var jdbc = db.jdbc();
        Map<String, Open> open = new HashMap<>();
        jdbc.query("SELECT id, rule_key, tenant_id, last_notified_at, pending_notice, "
                + "(last_notified_at IS NOT NULL OR cardinality(notice_sent_to) > 0) AS told "
                + "FROM admin_alert_state WHERE resolved_at IS NULL FOR UPDATE", rs -> {
            UUID tid = (UUID) rs.getObject("tenant_id");
            Timestamp ln = rs.getTimestamp("last_notified_at");
            open.put(key(rs.getString("rule_key"), tid),
                    new Open((UUID) rs.getObject("id"), rs.getString("rule_key"), tid, ln == null ? null : ln.toInstant(),
                            rs.getString("pending_notice"), rs.getBoolean("told")));
        });
        Set<String> firingKeys = new HashSet<>();
        Timestamp ts = Timestamp.from(now);

        for (Firing f : ev.firings()) {
            String k = key(f.ruleKey(), f.tenantId());
            firingKeys.add(k);
            String details = json(f.numbers());
            Open o = open.get(k);
            if (o == null) {
                jdbc.update("""
                        INSERT INTO admin_alert_state (rule_key, tenant_id, first_fired_at, last_seen_at, details,
                                                       pending_notice, pending_since)
                        VALUES (?, ?, ?, ?, ?::jsonb, 'firing', ?)
                        ON CONFLICT (rule_key, COALESCE(tenant_id, '00000000-0000-0000-0000-000000000000'::uuid))
                        DO UPDATE SET first_fired_at = EXCLUDED.first_fired_at, last_seen_at = EXCLUDED.last_seen_at,
                                      last_notified_at = NULL, resolved_at = NULL, resolve_notified_at = NULL,
                                      details = EXCLUDED.details, pending_notice = 'firing',
                                      pending_since = EXCLUDED.pending_since, notice_sent_to = '{}'""",
                        f.ruleKey(), f.tenantId(), ts, ts, details, ts);
            } else if (o.pending() == null && o.lastNotifiedAt() != null
                    && !o.lastNotifiedAt().plus(HealthThresholds.RENOTIFY_EVERY).isAfter(now)) {
                jdbc.update("UPDATE admin_alert_state SET last_seen_at = ?, details = ?::jsonb, "
                        + "pending_notice = 'still_firing', pending_since = ?, notice_sent_to = '{}' WHERE id = ?",
                        ts, details, ts, o.id());
            } else {
                // Still firing, nothing new owed (or a notice is still being delivered): refresh the numbers only.
                jdbc.update("UPDATE admin_alert_state SET last_seen_at = ?, details = ?::jsonb WHERE id = ?",
                        ts, details, o.id());
            }
        }

        Set<String> unknownPlatform = new HashSet<>(ev.unknownPlatformRules());
        Set<UUID> unknownTenants = new HashSet<>(ev.unknownTenants());
        for (Map.Entry<String, Open> e : open.entrySet()) {
            if (firingKeys.contains(e.getKey())) continue;
            Open o = e.getValue();
            if (o.tenantId() == null && unknownPlatform.contains(o.rule())) continue;
            if (o.tenantId() != null && unknownTenants.contains(o.tenantId())) continue;
            if (ev.unknownKeys().contains(e.getKey())) continue;
            boolean quiet = (o.tenantId() != null && ignored.contains(o.tenantId())) || quietKeys.contains(e.getKey());
            boolean gone = o.tenantId() != null && !ignored.contains(o.tenantId()) && !names.containsKey(o.tenantId());
            if (gone) continue; // not in this run's tenant list (cut by the loop's budget / cap) — unknown
            if (quiet || !o.anyoneTold()) {
                // Ignored now, or it cleared before any founder was told it fired: resolve without a notice.
                jdbc.update("UPDATE admin_alert_state SET resolved_at = ?, pending_notice = NULL, pending_since = NULL, "
                        + "notice_sent_to = '{}' WHERE id = ?", ts, o.id());
            } else {
                jdbc.update("UPDATE admin_alert_state SET resolved_at = ?, pending_notice = 'resolved', pending_since = ?, "
                        + "notice_sent_to = '{}' WHERE id = ?", ts, ts, o.id());
            }
        }
    }

    record Founder(UUID id, String email) {}

    record Pending(UUID id, String rule, UUID tenantId, String notice, Timestamp since, Map<String, Object> numbers,
                   Set<UUID> sentTo) {}

    /**
     * Sends every pending notice: one digest per founder who hasn't had them, each through the limiter; marks per
     * founder after the send returned; completes the notices every active founder has. Never throws. Returns the number
     * of e-mails delivered.
     */
    int deliver(Map<UUID, String> names) {
        List<Founder> founders;
        List<Pending> pending;
        try {
            founders = db.jdbc().query("SELECT id, email FROM admin_users WHERE disabled_at IS NULL ORDER BY created_at",
                    (rs, i) -> new Founder((UUID) rs.getObject("id"), rs.getString("email")));
            pending = db.jdbc().query("""
                    SELECT id, rule_key, tenant_id, pending_notice, pending_since, details::text AS details, notice_sent_to
                      FROM admin_alert_state WHERE pending_notice IS NOT NULL
                     ORDER BY pending_since, rule_key, id""", (rs, i) -> {
                java.sql.Array arr = rs.getArray("notice_sent_to");
                Set<UUID> sent = new HashSet<>();
                if (arr != null) for (Object o : (Object[]) arr.getArray()) sent.add((UUID) o);
                return new Pending((UUID) rs.getObject("id"), rs.getString("rule_key"), (UUID) rs.getObject("tenant_id"),
                        rs.getString("pending_notice"), rs.getTimestamp("pending_since"), numbers(rs.getString("details")),
                        sent);
            });
        } catch (RuntimeException e) {
            log.warn("founder alerts: pending notices unreadable ({})", e.getClass().getSimpleName());
            return 0;
        }
        if (pending.isEmpty() || founders.isEmpty()) return 0;

        int delivered = 0, failed = 0;
        for (Founder f : founders) {
            List<Pending> owed = pending.stream().filter(p -> !p.sentTo().contains(f.id())).toList();
            if (owed.isEmpty()) continue;
            List<Mail> items = new ArrayList<>();
            for (Pending p : owed) {
                String what = NOTICE_WORDS.get(p.notice());
                String name = p.tenantId() == null ? null : names.getOrDefault(p.tenantId(), "a merchant");
                items.add(mail(what, p.rule(), name, "resolved".equals(p.notice()) ? Map.of() : p.numbers()));
            }
            String subject = items.size() == 1 ? items.get(0).subject()
                    : items.size() + " alert updates — " + items.get(0).subject() + " (+" + (items.size() - 1) + " more)";
            try {
                limiter.acquire();
                mailer.sendAlertNow(f.email(), subject, items.stream().map(Mail::lines).toList());
            } catch (RuntimeException e) {
                failed++;
                log.warn("founder alert email not sent admin={} notices={} ({}) — retried next run", f.id(), owed.size(),
                        EmailSendException.describe(e));
                continue;
            }
            delivered++;
            // Recorded per notice, only while it is still the very notice that was sent (same kind, same pending_since).
            for (Pending p : owed) {
                try {
                    db.jdbc().update("UPDATE admin_alert_state SET notice_sent_to = array_append(notice_sent_to, ?) "
                            + "WHERE id = ? AND pending_notice = ? AND pending_since = ? AND NOT (? = ANY (notice_sent_to))",
                            f.id(), p.id(), p.notice(), p.since(), f.id());
                } catch (RuntimeException e) {
                    log.warn("founder alerts: sent to admin={} but not recorded ({})", f.id(), e.getClass().getSimpleName());
                }
            }
        }
        try {
            db.jdbc().update("""
                    UPDATE admin_alert_state
                       SET last_notified_at = CASE WHEN pending_notice = 'resolved' THEN last_notified_at ELSE now() END,
                           resolve_notified_at = CASE WHEN pending_notice = 'resolved' THEN now() ELSE resolve_notified_at END,
                           pending_notice = NULL, pending_since = NULL, notice_sent_to = '{}'
                     WHERE pending_notice IS NOT NULL
                       AND ARRAY(SELECT id FROM admin_users WHERE disabled_at IS NULL) <@ notice_sent_to""");
        } catch (RuntimeException e) {
            log.warn("founder alerts: completing notices failed ({})", e.getClass().getSimpleName());
        }
        if (delivered + failed > 0) log.info("founder alerts: {} e-mail(s) sent, {} failed", delivered, failed);
        return delivered;
    }

    private static Map<String, Object> numbers(String json) {
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> m = JSON.readValue(json == null ? "{}" : json, LinkedHashMap.class);
            return m;
        } catch (Exception e) {
            return Map.of();
        }
    }

    static Mail mail(String what, String rule, String tenantName, Map<String, Object> numbers) {
        String title = RULE_TITLES.getOrDefault(rule, rule);
        List<String> lines = new ArrayList<>();
        lines.add("Alert: " + title + " (" + rule + ")");
        lines.add("Status: " + what);
        lines.add("Merchant: " + (tenantName == null ? "platform-wide" : tenantName));
        for (Map.Entry<String, Object> n : numbers.entrySet()) {
            lines.add(n.getKey().replace('_', ' ') + ": " + (n.getValue() == null ? "unknown" : n.getValue()));
        }
        String subject = what + " — " + title + (tenantName == null ? "" : " — " + tenantName);
        return new Mail(subject, lines);
    }

    static String key(String rule, UUID tenantId) {
        return rule + "|" + (tenantId == null ? NO_TENANT : tenantId);
    }

    private static String json(Map<String, Object> m) {
        try {
            return JSON.writeValueAsString(m);
        } catch (Exception e) {
            return "{}";
        }
    }
}
