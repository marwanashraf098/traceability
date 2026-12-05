package com.traceability.admin.platform;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.admin.AdminDb;
import com.traceability.admin.AdminMailer;
import com.traceability.admin.platform.HealthRules.Evaluation;
import com.traceability.admin.platform.HealthRules.Firing;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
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
@Service
public class FounderAlerts {

    private static final Logger log = LoggerFactory.getLogger(FounderAlerts.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    static final UUID NO_TENANT = new UUID(0, 0);

    static final Map<String, String> RULE_TITLES = Map.of(
            "webhook_stall", "Shopify webhooks stalled",
            "job_heartbeat_stale", "Background job server heartbeat stale",
            "failed_jobs", "Many background jobs failed",
            "connections_high", "Database connections high",
            "disconnected_store_webhooks", "Disconnected store still receiving webhooks",
            "bosta_poll_stale", "Bosta polling stale");

    private final AdminDb db;
    private final PlatformHealthService health;
    private final AdminMailer mailer;
    private final boolean enabled;

    public FounderAlerts(AdminDb db, PlatformHealthService health, AdminMailer mailer,
                         @Value("${traced.admin.alerts.enabled:false}") boolean enabled) {
        this.db = db;
        this.health = health;
        this.mailer = mailer;
        this.enabled = enabled;
    }

    public boolean enabled() {
        return enabled && db.available();
    }

    record Mail(String subject, List<String> lines) {}

    record Open(UUID id, String rule, UUID tenantId, Instant lastNotifiedAt) {}

    /** One run. Returns the number of e-mails queued (each goes to every active admin); -1 when switched off. */
    public int run() {
        if (!enabled()) return -1;
        PlatformHealthService.Snapshot s = health.fresh();
        Instant now = Instant.now();
        Evaluation ev = HealthRules.evaluate(s.platform(), s.tenants(), now);
        Set<UUID> ignored = new HashSet<>();
        for (AdminTenantLoop.Tenant t : s.ignored()) ignored.add(t.id());
        Map<UUID, String> names = new HashMap<>();
        for (HealthRules.TenantInput t : s.tenants()) names.put(t.tenantId(), t.name());

        List<Mail> mails = db.inTx(() -> apply(ev, ignored, names, now));
        for (Mail m : mails) mailer.notifyAlert(m.subject(), m.lines());
        if (!mails.isEmpty()) log.info("founder alerts: {} email(s) queued", mails.size());
        return mails.size();
    }

    List<Mail> apply(Evaluation ev, Set<UUID> ignored, Map<UUID, String> names, Instant now) {
        var jdbc = db.jdbc();
        Map<String, Open> open = new HashMap<>();
        jdbc.query("SELECT id, rule_key, tenant_id, last_notified_at FROM admin_alert_state WHERE resolved_at IS NULL "
                + "FOR UPDATE", rs -> {
            UUID tid = (UUID) rs.getObject("tenant_id");
            Timestamp ln = rs.getTimestamp("last_notified_at");
            open.put(key(rs.getString("rule_key"), tid),
                    new Open((UUID) rs.getObject("id"), rs.getString("rule_key"), tid, ln == null ? null : ln.toInstant()));
        });
        List<Mail> mails = new ArrayList<>();
        Set<String> firingKeys = new HashSet<>();
        Timestamp ts = Timestamp.from(now);

        for (Firing f : ev.firings()) {
            String k = key(f.ruleKey(), f.tenantId());
            firingKeys.add(k);
            String details = json(f.numbers());
            Open o = open.get(k);
            if (o == null) {
                jdbc.update("""
                        INSERT INTO admin_alert_state (rule_key, tenant_id, first_fired_at, last_seen_at, last_notified_at,
                                                       details)
                        VALUES (?, ?, ?, ?, ?, ?::jsonb)
                        ON CONFLICT (rule_key, COALESCE(tenant_id, '00000000-0000-0000-0000-000000000000'::uuid))
                        DO UPDATE SET first_fired_at = EXCLUDED.first_fired_at, last_seen_at = EXCLUDED.last_seen_at,
                                      last_notified_at = EXCLUDED.last_notified_at, resolved_at = NULL,
                                      resolve_notified_at = NULL, details = EXCLUDED.details""",
                        f.ruleKey(), f.tenantId(), ts, ts, ts, details);
                mails.add(mail("FIRING", f.ruleKey(), f.tenantName(), f.numbers()));
            } else if (o.lastNotifiedAt() == null
                    || !o.lastNotifiedAt().plus(HealthThresholds.RENOTIFY_EVERY).isAfter(now)) {
                jdbc.update("UPDATE admin_alert_state SET last_seen_at = ?, last_notified_at = ?, details = ?::jsonb "
                        + "WHERE id = ?", ts, ts, details, o.id());
                mails.add(mail("STILL FIRING", f.ruleKey(), f.tenantName(), f.numbers()));
            } else {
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
            boolean quiet = o.tenantId() != null && ignored.contains(o.tenantId());
            boolean gone = o.tenantId() != null && !ignored.contains(o.tenantId()) && !names.containsKey(o.tenantId());
            if (gone) continue; // not in this run's tenant list (cut by the loop's budget / cap) — unknown
            jdbc.update("UPDATE admin_alert_state SET resolved_at = ?, resolve_notified_at = ? WHERE id = ?",
                    ts, ts, o.id());
            if (!quiet) mails.add(mail("RESOLVED", o.rule(), o.tenantId() == null ? null : names.get(o.tenantId()), Map.of()));
        }
        return mails;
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
