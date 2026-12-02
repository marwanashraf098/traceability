package com.traceability.billing.renewal;

import com.traceability.billing.checkout.BillingKashier;
import com.traceability.billing.kashier.KashierClient;
import com.traceability.billing.kashier.KashierProvider;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Kashier S5 — ops endpoints (no JWT; {@link OpsSecretGuard} — X-Ops-Secret, unset → 404).
 *
 * <ul>
 *   <li>{@code POST /api/v1/ops/billing/renew-now {tenantId}} — runs the real renewal for one subscription NOW,
 *       without the due-date check (it charges the next period early). <b>Permanently TEST-ONLY:</b> refused (409
 *       LIVE_MODE_REFUSED) unless the running Kashier mode is test, and refused (409 LIVE_SUBSCRIPTION_REFUSED) for a
 *       subscription whose card was saved in live mode. Not gated by KASHIER_RENEWALS_ENABLED / dry run — it is an
 *       explicit, test-money action. Ledger rows carry actor 'ops'.</li>
 *   <li>{@code POST /api/v1/ops/billing/card-expiry-backfill {apply}} — fills {@code exp_month} / {@code exp_year} of
 *       active cards of the running mode that have none, by reading the card's Kashier session back (read only). Dry
 *       run unless {@code apply} is true. Counts only in the answer.</li>
 *   <li>{@code POST /api/v1/ops/billing/attempts/{id}/resolve {apply}} (S5.1) — resolves ONE stuck renewal attempt
 *       (failed_ambiguous / needs_review, sent ≥ 30 min ago) from a FRESH exact-reference Kashier lookup made at call
 *       time ({@link BillingRenewalService#opsResolve}); never from anything the caller says. Dry run unless
 *       {@code apply} is true. Test and live.</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/ops/billing")
public class BillingOpsController {

    private static final Logger log = LoggerFactory.getLogger(BillingOpsController.class);

    private final OpsSecretGuard guard;
    private final KashierProvider provider;
    private final BillingRenewalService service;
    private final BillingKashier sessions;
    private final JdbcTemplate ownerJdbc;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    public BillingOpsController(OpsSecretGuard guard, KashierProvider provider, BillingRenewalService service,
                                BillingKashier sessions, @FlywayDataSource DataSource ownerDs, JdbcTemplate jdbc,
                                PlatformTransactionManager txm) {
        this.guard = guard;
        this.provider = provider;
        this.service = service;
        this.sessions = sessions;
        this.ownerJdbc = new JdbcTemplate(ownerDs);
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txm);
    }

    @PostMapping("/renew-now")
    public ResponseEntity<Map<String, Object>> renewNow(
            @RequestHeader(value = OpsSecretGuard.HEADER, required = false) String secret,
            @RequestBody(required = false) Map<String, Object> body) {
        guard.check(secret);
        UUID tenantId = uuid(body == null ? null : body.get("tenantId"));
        if (tenantId == null) return code(HttpStatus.BAD_REQUEST, "TENANT_ID_REQUIRED");
        if (!provider.available()) return code(HttpStatus.CONFLICT, "KASHIER_OFF");
        if (!"test".equals(service.runningMode())) return code(HttpStatus.CONFLICT, "LIVE_MODE_REFUSED");
        List<Map<String, Object>> subs = TenantContext.runAs(tenantId, () -> tx.execute(s -> jdbc.queryForList(
                "SELECT id, mode FROM billing_subscriptions WHERE tenant_id = ?", tenantId)));
        if (subs == null || subs.isEmpty()) return code(HttpStatus.NOT_FOUND, "NO_SUBSCRIPTION");
        if (!"test".equals(subs.get(0).get("mode"))) return code(HttpStatus.CONFLICT, "LIVE_SUBSCRIPTION_REFUSED");
        UUID subId = (UUID) subs.get(0).get("id");

        BillingRenewalService.Outcome outcome = service.renew(tenantId, subId, null, "ops_renew_now", false);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("outcome", outcome.name());
        TenantContext.runAs(tenantId, () -> tx.execute(s -> {
            List<Map<String, Object>> last = jdbc.queryForList("""
                    SELECT a.id, a.status, a.response_code FROM billing_charge_attempts a
                      JOIN billing_periods p ON p.id = a.period_id
                     WHERE a.tenant_id = ? AND a.kind = 'renewal' AND p.subscription_id = ?
                     ORDER BY a.created_at DESC LIMIT 1
                    """, tenantId, subId);
            if (!last.isEmpty()) {
                out.put("attemptId", last.get(0).get("id").toString());
                out.put("attemptStatus", last.get(0).get("status"));
                if (last.get(0).get("response_code") != null) out.put("code", last.get(0).get("response_code"));
            }
            Map<String, Object> sub = jdbc.queryForMap("SELECT state, current_period_end FROM billing_subscriptions "
                    + "WHERE id = ?", subId);
            out.put("subscriptionState", sub.get("state"));
            out.put("currentPeriodEnd", String.valueOf(sub.get("current_period_end")));
            return null;
        }));
        log.info("billing ops renew-now tenant={} outcome={}", tenantId, outcome);
        return ResponseEntity.ok(out);
    }

    @PostMapping("/attempts/{attemptId}/resolve")
    public ResponseEntity<Map<String, Object>> resolve(
            @RequestHeader(value = OpsSecretGuard.HEADER, required = false) String secret,
            @PathVariable("attemptId") String attemptIdText,
            @RequestBody(required = false) Map<String, Object> body) {
        guard.check(secret);
        UUID attemptId = uuid(attemptIdText);
        if (attemptId == null) return code(HttpStatus.BAD_REQUEST, "ATTEMPT_ID_REQUIRED");
        if (!provider.available()) return code(HttpStatus.CONFLICT, "KASHIER_OFF");
        boolean apply = body != null && Boolean.TRUE.equals(body.get("apply"));
        // The owner pool only maps the id to its tenant; everything else runs as app_user under that tenant.
        List<UUID> tenant = ownerJdbc.queryForList("SELECT tenant_id FROM billing_charge_attempts WHERE id = ?",
                UUID.class, attemptId);
        if (tenant.isEmpty()) return code(HttpStatus.NOT_FOUND, "ATTEMPT_NOT_FOUND");

        BillingRenewalService.OpsResolution r = service.opsResolve(tenant.get(0), attemptId, apply);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("attemptId", attemptId.toString());
        out.put("tenantId", tenant.get(0).toString());
        out.put("apply", apply);
        if (r.statusBefore() != null) out.put("statusBefore", r.statusBefore());
        if (r.found() != null) out.put("found", r.found());
        if (r.refusal() != null) {
            out.put("code", r.refusal());
            log.info("billing ops resolve refused attempt={} code={}", attemptId, r.refusal());
            HttpStatus status = switch (r.refusal()) {
                case "NOT_A_RENEWAL_ATTEMPT" -> HttpStatus.NOT_FOUND;
                case "LOOKUP_FAILED" -> HttpStatus.BAD_GATEWAY;
                default -> HttpStatus.CONFLICT;
            };
            return ResponseEntity.status(status).body(out);
        }
        out.put(apply ? "action" : "wouldDo", r.action());
        if (apply) {
            out.put("applied", r.applied());
            out.put("statusAfter", r.statusAfter());
        }
        return ResponseEntity.ok(out);
    }

    @PostMapping("/card-expiry-backfill")
    public ResponseEntity<Map<String, Object>> cardExpiryBackfill(
            @RequestHeader(value = OpsSecretGuard.HEADER, required = false) String secret,
            @RequestBody(required = false) Map<String, Object> body) {
        guard.check(secret);
        if (!provider.available()) return code(HttpStatus.CONFLICT, "KASHIER_OFF");
        boolean apply = body != null && Boolean.TRUE.equals(body.get("apply"));
        String mode = service.runningMode();
        List<Map<String, Object>> cards = ownerJdbc.queryForList("""
                SELECT tenant_id, id, kashier_session_id FROM billing_payment_methods
                 WHERE status = 'active' AND mode = ? AND kashier_session_id IS NOT NULL
                   AND (exp_month IS NULL OR exp_year IS NULL)
                 ORDER BY created_at LIMIT 200
                """, mode);
        int filled = 0, wouldFill = 0, noExpiry = 0, errors = 0;
        for (Map<String, Object> c : cards) {
            UUID tenantId = (UUID) c.get("tenant_id");
            UUID id = (UUID) c.get("id");
            KashierClient.SessionPayment p;
            try {
                p = sessions.sessionPayment((String) c.get("kashier_session_id"));   // read only, no transaction
            } catch (RuntimeException e) {
                errors++;
                continue;
            }
            if (p == null || p.expMonth() == null || p.expYear() == null) {
                noExpiry++;
                continue;
            }
            if (!apply) {
                wouldFill++;
                continue;
            }
            Integer n = TenantContext.runAs(tenantId, () -> tx.execute(s -> jdbc.update("""
                    UPDATE billing_payment_methods SET exp_month = ?, exp_year = ?
                     WHERE id = ? AND tenant_id = ? AND exp_month IS NULL AND exp_year IS NULL
                    """, p.expMonth(), p.expYear(), id, tenantId)));
            if (n != null && n == 1) filled++;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("apply", apply);
        out.put("cards", cards.size());
        out.put(apply ? "filled" : "wouldFill", apply ? filled : wouldFill);
        out.put("noExpiry", noExpiry);
        out.put("errors", errors);
        log.info("billing ops card expiry backfill {}", out);
        return ResponseEntity.ok(out);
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
