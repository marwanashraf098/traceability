package com.traceability.billing.recovery;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Kashier S6a — /me's {@code billingNotice}: the owner's top bar while the subscription is {@code past_due}
 * ({@code {kind: "past_due", reason: "declined" | "other", downgradeAt}}). Owner only, billing on (the caller checks
 * BillingRollout), and only while Pay now is switched on ({@code TRACED_BILLING_PAY_NOW_ENABLED}) — off, every /me is
 * unchanged. Runs in the caller's transaction (tenant context set). The downgrade time is {@link BillingDowngrade}'s.
 */
@Component
public class BillingPastDueNotice {

    public static final String ME_KEY = "billingNotice";

    private final JdbcTemplate jdbc;
    private final BillingRecoverySettings settings;

    public BillingPastDueNotice(JdbcTemplate jdbc, BillingRecoverySettings settings) {
        this.jdbc = jdbc;
        this.settings = settings;
    }

    public Map<String, Object> forMe(UUID tenantId) {
        if (!settings.payNowEnabled()) return null;
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT s.past_due_since,
                       EXISTS (SELECT 1 FROM billing_periods p
                                 JOIN billing_charge_attempts a ON a.period_id = p.id AND a.status = 'declined'
                                WHERE p.subscription_id = s.id AND p.tenant_id = s.tenant_id
                                  AND p.period_start = s.current_period_end AND p.status = 'open') AS declined
                  FROM billing_subscriptions s
                 WHERE s.tenant_id = ? AND s.state = 'past_due' AND s.past_due_since IS NOT NULL
                """, tenantId);
        if (rows.isEmpty()) return null;
        Object since = rows.get(0).get("past_due_since");
        Instant s = since instanceof OffsetDateTime o ? o.toInstant() : ((java.sql.Timestamp) since).toInstant();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("kind", "past_due");
        out.put("reason", Boolean.TRUE.equals(rows.get(0).get("declined")) ? "declined" : "other");
        out.put("downgradeAt", BillingDowngrade.downgradeAt(s, settings.downgradeMinGrace()).toString());
        return out;
    }
}
