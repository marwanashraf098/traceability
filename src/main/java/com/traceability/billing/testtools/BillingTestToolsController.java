package com.traceability.billing.testtools;

import com.traceability.review.OpsSecretGuard;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

/**
 * Billing test tools X1–X4 (no JWT; X-Ops-Secret). Off ({@code TRACED_BILLING_TEST_TOOLS_ENABLED} false, or
 * KASHIER_MODE=live) → 404 from {@link BillingTestToolsOffFilter} before the body is read, and again here. Every call
 * is a dry run unless {@code "apply": true}. Rules: {@link BillingTestTools}; runbook:
 * docs/runbooks/billing-test-mode-e2e.md.
 * <ul>
 *   <li>{@code POST /delete-card-token {tenantId, apply}} — X1</li>
 *   <li>{@code POST /end-period-now {tenantId, inDays?, apply}} — X2</li>
 *   <li>{@code POST /backdate {tenantId, what, days?, month?, year?, apply}} — X3</li>
 *   <li>{@code POST /run-daily {tenantId, job, apply}} — X4</li>
 * </ul>
 */
@RestController
@RequestMapping(BillingTestToolsOffFilter.PREFIX)
public class BillingTestToolsController {

    private final BillingTestToolsSettings settings;
    private final OpsSecretGuard guard;
    private final BillingTestTools tools;

    public BillingTestToolsController(BillingTestToolsSettings settings, OpsSecretGuard guard, BillingTestTools tools) {
        this.settings = settings;
        this.guard = guard;
        this.tools = tools;
    }

    @PostMapping("/delete-card-token")
    public ResponseEntity<Map<String, Object>> deleteCardToken(
            @RequestHeader(value = OpsSecretGuard.HEADER, required = false) String secret,
            @RequestBody(required = false) Map<String, Object> body) {
        ResponseEntity<Map<String, Object>> off = check(secret);
        if (off != null) return off;
        return answer(tools.deleteCardToken(uuid(body, "tenantId"), apply(body)));
    }

    @PostMapping("/end-period-now")
    public ResponseEntity<Map<String, Object>> endPeriodNow(
            @RequestHeader(value = OpsSecretGuard.HEADER, required = false) String secret,
            @RequestBody(required = false) Map<String, Object> body) {
        ResponseEntity<Map<String, Object>> off = check(secret);
        if (off != null) return off;
        Integer days;
        try {
            days = integer(body, "inDays");
        } catch (IllegalArgumentException e) {
            return bad("BAD_DAYS");
        }
        return answer(tools.endPeriodNow(uuid(body, "tenantId"), days, apply(body)));
    }

    @PostMapping("/backdate")
    public ResponseEntity<Map<String, Object>> backdate(
            @RequestHeader(value = OpsSecretGuard.HEADER, required = false) String secret,
            @RequestBody(required = false) Map<String, Object> body) {
        ResponseEntity<Map<String, Object>> off = check(secret);
        if (off != null) return off;
        Integer days, month, year;
        try {
            days = integer(body, "days");
            month = integer(body, "month");
            year = integer(body, "year");
        } catch (IllegalArgumentException e) {
            return bad("BAD_NUMBER");
        }
        return answer(tools.backdate(uuid(body, "tenantId"), string(body, "what"), days, month, year, apply(body)));
    }

    @PostMapping("/run-daily")
    public ResponseEntity<Map<String, Object>> runDaily(
            @RequestHeader(value = OpsSecretGuard.HEADER, required = false) String secret,
            @RequestBody(required = false) Map<String, Object> body) {
        ResponseEntity<Map<String, Object>> off = check(secret);
        if (off != null) return off;
        return answer(tools.runDaily(uuid(body, "tenantId"), string(body, "job"), apply(body)));
    }

    private ResponseEntity<Map<String, Object>> check(String secret) {
        if (!settings.enabled()) return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("code", "NOT_FOUND"));
        guard.check(secret);
        return null;
    }

    private static ResponseEntity<Map<String, Object>> answer(BillingTestTools.Result r) {
        return ResponseEntity.status(r.status()).body(r.body());
    }

    private static ResponseEntity<Map<String, Object>> bad(String code) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("code", code));
    }

    private static boolean apply(Map<String, Object> body) {
        return body != null && Boolean.TRUE.equals(body.get("apply"));
    }

    private static String string(Map<String, Object> body, String key) {
        Object v = body == null ? null : body.get(key);
        return v == null ? null : v.toString();
    }

    private static Integer integer(Map<String, Object> body, String key) {
        Object v = body == null ? null : body.get(key);
        if (v == null) return null;
        if (v instanceof Integer i) return i;
        try {
            return Integer.valueOf(v.toString().strip());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(key);
        }
    }

    private static UUID uuid(Map<String, Object> body, String key) {
        String s = string(body, key);
        if (s == null) return null;
        try {
            return UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
