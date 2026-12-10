package com.traceability.billing.keep;

import com.traceability.review.OpsSecretGuard;
import com.traceability.tenancy.TenantContext;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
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

/**
 * Paid plan gate (2026-12-10) — {@code POST /api/v1/ops/billing/tenants/{tenantId}/keep-required
 * {keepRequired, apply}} (no JWT; {@link OpsSecretGuard}): marks (keepRequired true) or unmarks (false) a paid
 * subscription keep-required, so the plan gate opens (or lifts) for it. Dry run unless {@code apply} is true; one
 * {@code billing_events} row (actor ops) per real change. Refused for Max, an exempt / demo / review tenant or a
 * tenant with no active / past_due paid plan (NOT_ON_A_GATED_PAID_PLAN). Runs as app_user under the tenant.
 */
@RestController
@RequestMapping("/api/v1/ops/billing")
public class KeepRequiredOpsController {

    private final OpsSecretGuard guard;
    private final PaidPlanFit fit;
    private final JdbcTemplate ownerJdbc;
    private final TransactionTemplate tx;
    private final com.traceability.billing.freegate.FreeGates gates;

    public KeepRequiredOpsController(OpsSecretGuard guard, PaidPlanFit fit, @FlywayDataSource DataSource ownerDs,
                                     PlatformTransactionManager txm,
                                     com.traceability.billing.freegate.FreeGates gates) {
        this.guard = guard;
        this.fit = fit;
        this.ownerJdbc = new JdbcTemplate(ownerDs);
        this.tx = new TransactionTemplate(txm);
        this.gates = gates;
    }

    @PostMapping("/tenants/{tenantId}/keep-required")
    public ResponseEntity<Map<String, Object>> keepRequired(
            @RequestHeader(value = OpsSecretGuard.HEADER, required = false) String secret,
            @PathVariable("tenantId") String tenantIdText,
            @RequestBody(required = false) Map<String, Object> body) {
        guard.check(secret);
        UUID tenantId;
        try {
            tenantId = UUID.fromString(tenantIdText);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("code", "TENANT_ID_REQUIRED"));
        }
        Integer exists = ownerJdbc.queryForObject("SELECT count(*) FROM tenants WHERE id = ?", Integer.class, tenantId);
        if (exists == null || exists == 0) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("code", "NO_TENANT"));
        }
        if (body == null || !(body.get("keepRequired") instanceof Boolean keep)) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("code", "KEEP_REQUIRED_MISSING"));
        }
        boolean apply = Boolean.TRUE.equals(body.get("apply"));
        Map<String, Object> out = TenantContext.runAs(tenantId, () -> tx.execute(s -> fit.ops(tenantId, keep, apply)));
        if (apply) gates.invalidate(tenantId);
        if (out != null && "NOT_ON_A_GATED_PAID_PLAN".equals(out.get("code"))) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(out);
        }
        return ResponseEntity.ok(out);
    }
}
