package com.traceability.billing.plan;

import com.traceability.review.OpsSecretGuard;
import org.springframework.boot.autoconfigure.flyway.FlywayDataSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.sql.DataSource;
import java.util.Map;
import java.util.UUID;

/**
 * Kashier S7a — {@code POST /api/v1/ops/billing/tenants/{tenantId}/close {apply}} (no JWT; {@link OpsSecretGuard}):
 * account deletion's billing step — Free NOW, open periods void, every saved card deleted (the Kashier token after
 * commit). No refund. Refused (409 ATTEMPT_IN_FLIGHT) while any charge attempt is in flight. Dry run unless
 * {@code apply} is true. Test and live. Counts only in the answer.
 */
@RestController
@RequestMapping("/api/v1/ops/billing")
public class BillingCloseOpsController {

    private final OpsSecretGuard guard;
    private final BillingLifecycle lifecycle;
    private final JdbcTemplate ownerJdbc;

    public BillingCloseOpsController(OpsSecretGuard guard, BillingLifecycle lifecycle,
                                     @FlywayDataSource DataSource ownerDs) {
        this.guard = guard;
        this.lifecycle = lifecycle;
        this.ownerJdbc = new JdbcTemplate(ownerDs);
    }

    @PostMapping("/tenants/{tenantId}/close")
    public ResponseEntity<Map<String, Object>> close(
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
        boolean apply = body != null && Boolean.TRUE.equals(body.get("apply"));
        BillingLifecycle.CloseResult r = lifecycle.closeBilling(tenantId, apply);
        if (r.refused() != null) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("code", "ATTEMPT_IN_FLIGHT"));
        }
        return ResponseEntity.ok(r.toMap());
    }
}
