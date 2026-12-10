package com.traceability.billing.trial;

import com.traceability.billing.BillingLaunch;
import com.traceability.billing.BillingRollout;
import com.traceability.billing.BillingSubscriptionWriter;
import com.traceability.demo.DemoSeeder;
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
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Kashier S8 (decision 3) — {@code POST /api/v1/ops/billing/trial-backfill {apply}} (no JWT; {@link OpsSecretGuard} —
 * X-Ops-Secret, unset → 404). Gives a trial row to every real merchant (not demo, not a simulated-courier review
 * tenant) that has NO subscription row and whose paid start date is after 10 Dec 2026 (signed up on/after 27 Nov,
 * Cairo) and still ahead — ending at {@link BillingLaunch#trialEndsAt} of its own signup, so the trial ends exactly on
 * the date the announcement promised. Tenants created earlier get nothing (no trial; unlimited until 10 Dec, then Free).
 * Dry run unless {@code apply} is true; 409 TRIAL_OFF unless {@code TRACED_BILLING_TRIAL_ENABLED}. Idempotent (the
 * writer only inserts where there is no row). The answer lists tenant ids and end instants only.
 */
@RestController
@RequestMapping("/api/v1/ops/billing")
public class BillingTrialOpsController {

    private static final Logger log = LoggerFactory.getLogger(BillingTrialOpsController.class);

    private final OpsSecretGuard guard;
    private final BillingTrialSettings settings;
    private final JdbcTemplate ownerJdbc;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private Clock clock;

    public BillingTrialOpsController(OpsSecretGuard guard, BillingTrialSettings settings,
                                     @FlywayDataSource DataSource ownerDs, JdbcTemplate jdbc,
                                     PlatformTransactionManager txm, Clock clock) {
        this.guard = guard;
        this.settings = settings;
        this.ownerJdbc = new JdbcTemplate(ownerDs);
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txm);
        this.clock = clock;
    }

    /** Tests only. */
    public void setClock(Clock clock) {
        this.clock = clock;
    }

    @PostMapping("/trial-backfill")
    public ResponseEntity<Map<String, Object>> backfill(
            @RequestHeader(value = OpsSecretGuard.HEADER, required = false) String secret,
            @RequestBody(required = false) Map<String, Object> body) {
        guard.check(secret);
        if (!settings.enabled()) return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("code", "TRIAL_OFF"));
        boolean apply = body != null && Boolean.TRUE.equals(body.get("apply"));
        Instant now = clock.instant();
        // Owner pool: candidate ids only. Each tenant is then checked and written as app_user under its own RLS.
        List<Map<String, Object>> rows = ownerJdbc.queryForList("""
                SELECT t.id, t.created_at FROM tenants t
                 WHERE NOT t.is_demo AND t.id <> ?
                   AND NOT EXISTS (SELECT 1 FROM billing_subscriptions s WHERE s.tenant_id = t.id)
                   AND NOT EXISTS (SELECT 1 FROM tenant_courier_simulation c WHERE c.tenant_id = t.id)
                 ORDER BY t.created_at, t.id
                """, DemoSeeder.DEMO_TENANT_ID);
        List<Map<String, Object>> out = new ArrayList<>();
        int created = 0;
        for (Map<String, Object> r : rows) {
            Instant signedUp = BillingTrials.instant(r.get("created_at"));
            if (!BillingLaunch.paidStartDate(signedUp).isAfter(BillingLaunch.paidPlansStart())) continue;
            Instant end = BillingLaunch.trialEndsAt(signedUp);
            if (!now.isBefore(end)) continue;
            UUID tenantId = (UUID) r.get("id");
            boolean wrote = false;
            if (apply) {
                Boolean w = TenantContext.runAs(tenantId, () -> tx.execute(s -> {
                    if (!BillingRollout.includedTenant(jdbc, tenantId)) return false;
                    Instant own = BillingLaunch.trialEndsAt(jdbc, tenantId);
                    return own != null && new BillingSubscriptionWriter(jdbc).startTrial(tenantId, own) != null;
                }));
                wrote = Boolean.TRUE.equals(w);
                if (wrote) created++;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("tenantId", tenantId.toString());
            m.put("trialEndsAt", end.toString());
            m.put("paidStartDate", BillingLaunch.paidStartDate(signedUp).toString());
            if (apply) m.put("created", wrote);
            out.add(m);
        }
        log.info("billing trial backfill apply={} candidates={} created={}", apply, out.size(), created);
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("apply", apply);
        res.put("candidates", out.size());
        res.put("created", created);
        res.put("tenants", out);
        return ResponseEntity.ok(res);
    }
}
