package com.traceability.billing.recovery;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.traceability.billing.BillingSubscriptionWriter;
import com.traceability.billing.renewal.BillingRenewalAlerter;
import com.traceability.review.OpsSecretGuard;
import com.traceability.tenancy.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.flyway.FlywayDataSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.sql.DataSource;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Kashier S6a — chargebacks, recorded by ops (no JWT; {@link OpsSecretGuard} — X-Ops-Secret, unset → 404). Kashier's
 * chargeback notification isn't documented, so Traced never infers one: the verifier only ALERTS on an operation it
 * doesn't know; ops confirms in Kashier's dashboard and records it here. Both are dry runs unless {@code apply} is true.
 *
 * <ul>
 *   <li>{@code POST /api/v1/ops/billing/attempts/{id}/chargeback {apply}} — a SUCCEEDED charge the bank reversed:
 *       {@code charged_back_at} set (the attempt stays 'succeeded' — the charge did happen), ledger
 *       {@code chargeback_recorded} (actor ops). An ACTIVE subscription becomes {@code past_due} (approved: a
 *       chargeback downgrades — the 03:00 job moves it to Free like a decline) and the owners get the "payment not
 *       collected" notice. The open review is a separate flag ({@code chargeback_resolved_at} NULL), never
 *       'needs_review', so it never blocks the downgrade; the daily reminder lists it.</li>
 *   <li>{@code POST /api/v1/ops/billing/attempts/{id}/chargeback/resolve {apply}} — ops is done with it:
 *       {@code chargeback_resolved_at} set, ledger {@code chargeback_resolved}. Changes nothing else (a moved-to-Free
 *       account stays on Free; the owner resubscribes through checkout).</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/ops/billing/attempts")
public class BillingChargebackOpsController {

    private static final Logger log = LoggerFactory.getLogger(BillingChargebackOpsController.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final OpsSecretGuard guard;
    private final BillingNotices notices;
    private final BillingRecoverySettings settings;
    private final BillingRenewalAlerter alerter;
    private final JdbcTemplate ownerJdbc;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    public BillingChargebackOpsController(OpsSecretGuard guard, BillingNotices notices, BillingRecoverySettings settings,
                                          BillingRenewalAlerter alerter, @FlywayDataSource DataSource ownerDs,
                                          JdbcTemplate jdbc, PlatformTransactionManager txm) {
        this.guard = guard;
        this.notices = notices;
        this.settings = settings;
        this.alerter = alerter;
        this.ownerJdbc = new JdbcTemplate(ownerDs);
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txm);
    }

    @PostMapping("/{id}/chargeback")
    public ResponseEntity<Map<String, Object>> chargeback(
            @RequestHeader(value = OpsSecretGuard.HEADER, required = false) String secret,
            @PathVariable("id") String id,
            @RequestBody(required = false) Map<String, Object> body) {
        guard.check(secret);
        UUID attemptId = uuid(id);
        if (attemptId == null) return code(HttpStatus.BAD_REQUEST, "ATTEMPT_ID_REQUIRED");
        boolean apply = body != null && Boolean.TRUE.equals(body.get("apply"));
        UUID tenantId = tenantOf(attemptId);
        if (tenantId == null) return code(HttpStatus.NOT_FOUND, "ATTEMPT_NOT_FOUND");

        Object out = TenantContext.runAs(tenantId, () -> tx.execute(s -> {
            jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", tenantId + ":billing-checkout");
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    SELECT a.status, a.kind, a.mode, a.amount_minor, a.charged_back_at, a.payment_method_id,
                           p.subscription_id
                      FROM billing_charge_attempts a
                      LEFT JOIN billing_periods p ON p.id = a.period_id AND p.tenant_id = a.tenant_id
                     WHERE a.id = ? AND a.tenant_id = ? FOR UPDATE OF a
                    """, attemptId, tenantId);
            if (rows.isEmpty()) return code(HttpStatus.NOT_FOUND, "ATTEMPT_NOT_FOUND");
            Map<String, Object> a = rows.get(0);
            if (!"succeeded".equals(a.get("status"))) return code(HttpStatus.CONFLICT, "NOT_SUCCEEDED");
            if (a.get("charged_back_at") != null) return code(HttpStatus.CONFLICT, "ALREADY_CHARGED_BACK");
            List<Map<String, Object>> subs = jdbc.queryForList(
                    "SELECT id, state, plan_code, interval FROM billing_subscriptions WHERE tenant_id = ? FOR UPDATE",
                    tenantId);
            Map<String, Object> sub = subs.isEmpty() ? null : subs.get(0);
            boolean willPastDue = sub != null && "active".equals(sub.get("state"));
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("tenantId", tenantId.toString());
            res.put("attemptId", attemptId.toString());
            res.put("kind", a.get("kind"));
            res.put("mode", a.get("mode"));
            res.put("amountMinor", a.get("amount_minor"));
            res.put("subscriptionState", sub == null ? "none" : sub.get("state"));
            res.put("subscriptionWillBePastDue", willPastDue);
            res.put("applied", apply);
            if (!apply) return res;

            jdbc.update("UPDATE billing_charge_attempts SET charged_back_at = now() WHERE id = ? AND charged_back_at IS NULL",
                    attemptId);
            UUID subId = sub == null ? null : (UUID) sub.get("id");
            boolean moved = willPastDue && new BillingSubscriptionWriter(jdbc).markPastDueChargeback(tenantId, subId);
            ObjectNode d = JSON.createObjectNode();
            d.put("attempt_id", attemptId.toString());
            d.put("kind", (String) a.get("kind"));
            d.put("mode", (String) a.get("mode"));
            d.put("amount_minor", ((Number) a.get("amount_minor")).longValue());
            d.put("past_due", moved);
            jdbc.update("INSERT INTO billing_events (tenant_id, subscription_id, type, actor_type, details) "
                    + "VALUES (?, ?, 'chargeback_recorded', 'ops', ?::jsonb)", tenantId, subId, d.toString());
            if (moved) {
                Instant since = jdbc.queryForObject("SELECT past_due_since FROM billing_subscriptions WHERE id = ?",
                        java.time.OffsetDateTime.class, subId).toInstant();
                ObjectNode p = JSON.createObjectNode();
                p.put("reason", "chargeback");
                p.put("plan_code", (String) sub.get("plan_code"));
                p.put("interval", (String) sub.get("interval"));
                p.put("amount_minor", ((Number) a.get("amount_minor")).longValue());
                p.put("downgrade_at", BillingDowngrade.downgradeAt(since, settings.downgradeMinGrace()).toString());
                if (a.get("payment_method_id") != null) {
                    jdbc.queryForList("SELECT brand, last4 FROM billing_payment_methods WHERE id = ? AND tenant_id = ?",
                            a.get("payment_method_id"), tenantId).stream().findFirst().ifPresent(c -> {
                                if (c.get("brand") != null) p.put("card_brand", (String) c.get("brand"));
                                if (c.get("last4") != null) p.put("card_last4", (String) c.get("last4"));
                            });
                }
                notices.queue(tenantId, "payment_failed", "chargeback:" + attemptId, (String) a.get("mode"), p);
            }
            res.put("subscriptionPastDue", moved);
            return res;
        }));
        if (out instanceof ResponseEntity<?> r) {
            @SuppressWarnings("unchecked")
            ResponseEntity<Map<String, Object>> e = (ResponseEntity<Map<String, Object>>) r;
            return e;
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> res = (Map<String, Object>) out;
        log.info("billing ops chargeback {} tenant={} attempt={} past_due={}", apply ? "recorded" : "dry run", tenantId,
                attemptId, res.get(apply ? "subscriptionPastDue" : "subscriptionWillBePastDue"));
        if (apply) {
            alerter.alert("Chargeback recorded",
                    "tenant " + tenantId + ", attempt " + attemptId + ": chargeback recorded by ops. Subscription moved "
                            + "to past_due: " + res.get("subscriptionPastDue") + ". Resolve it when done: POST "
                            + "/api/v1/ops/billing/attempts/" + attemptId + "/chargeback/resolve.");
        }
        return ResponseEntity.ok(res);
    }

    @PostMapping("/{id}/chargeback/resolve")
    public ResponseEntity<Map<String, Object>> resolve(
            @RequestHeader(value = OpsSecretGuard.HEADER, required = false) String secret,
            @PathVariable("id") String id,
            @RequestBody(required = false) Map<String, Object> body) {
        guard.check(secret);
        UUID attemptId = uuid(id);
        if (attemptId == null) return code(HttpStatus.BAD_REQUEST, "ATTEMPT_ID_REQUIRED");
        boolean apply = body != null && Boolean.TRUE.equals(body.get("apply"));
        UUID tenantId = tenantOf(attemptId);
        if (tenantId == null) return code(HttpStatus.NOT_FOUND, "ATTEMPT_NOT_FOUND");
        Object out = TenantContext.runAs(tenantId, () -> tx.execute(s -> {
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    SELECT charged_back_at, chargeback_resolved_at FROM billing_charge_attempts
                     WHERE id = ? AND tenant_id = ? FOR UPDATE
                    """, attemptId, tenantId);
            if (rows.isEmpty()) return code(HttpStatus.NOT_FOUND, "ATTEMPT_NOT_FOUND");
            if (rows.get(0).get("charged_back_at") == null) return code(HttpStatus.CONFLICT, "NOT_CHARGED_BACK");
            if (rows.get(0).get("chargeback_resolved_at") != null) return code(HttpStatus.CONFLICT, "ALREADY_RESOLVED");
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("tenantId", tenantId.toString());
            res.put("attemptId", attemptId.toString());
            res.put("applied", apply);
            if (!apply) return res;
            jdbc.update("UPDATE billing_charge_attempts SET chargeback_resolved_at = now() WHERE id = ? "
                    + "AND chargeback_resolved_at IS NULL", attemptId);
            ObjectNode d = JSON.createObjectNode();
            d.put("attempt_id", attemptId.toString());
            jdbc.update("INSERT INTO billing_events (tenant_id, type, actor_type, details) "
                    + "VALUES (?, 'chargeback_resolved', 'ops', ?::jsonb)", tenantId, d.toString());
            return res;
        }));
        if (out instanceof ResponseEntity<?> r) {
            @SuppressWarnings("unchecked")
            ResponseEntity<Map<String, Object>> e = (ResponseEntity<Map<String, Object>>) r;
            return e;
        }
        log.info("billing ops chargeback resolve {} tenant={} attempt={}", apply ? "applied" : "dry run", tenantId,
                attemptId);
        @SuppressWarnings("unchecked")
        Map<String, Object> res = (Map<String, Object>) out;
        return ResponseEntity.ok(res);
    }

    /** Owner pool: the attempt's tenant id only. */
    private UUID tenantOf(UUID attemptId) {
        List<UUID> t = ownerJdbc.queryForList("SELECT tenant_id FROM billing_charge_attempts WHERE id = ?", UUID.class,
                attemptId);
        return t.isEmpty() ? null : t.get(0);
    }

    private static UUID uuid(Object v) {
        if (v == null) return null;
        try {
            return UUID.fromString(v.toString());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static ResponseEntity<Map<String, Object>> code(HttpStatus status, String code) {
        return ResponseEntity.status(status).body(Map.of("code", code));
    }
}
