package com.traceability.billing;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.UUID;

/**
 * Kashier billing — the ONLY writer of {@code billing_subscriptions} (V251). Every INSERT / UPDATE of that table
 * lives in this class; {@code BillingSchemaTest.w1} scans src/main/java and fails on a write anywhere else.
 *
 * <p>Not a bean: built from the caller's JdbcTemplate so it joins the caller's transaction and runs as app_user
 * under RLS (the ReturnRequestLifecycle pattern).
 */
public final class BillingSubscriptionWriter {

    private final JdbcTemplate jdbc;

    public BillingSubscriptionWriter(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The plan a subscription is on. */
    public record Plan(String code, String interval, int version) {}

    /**
     * S4 — the first paid period starts: the tenant's subscription becomes {@code active} on {@code plan}, in
     * {@code mode} (the Kashier mode of the card that paid — S5 renews only rows of the running mode), for
     * [{@code periodStart}, {@code periodEnd}). Allowed only from no row, {@code free} or {@code trialing} (the rest
     * of a trial is dropped). Clears trial, cancel and schedule fields.
     *
     * @return the subscription id, or null when the tenant is already active / past_due (nothing written).
     */
    public UUID activateFirstPaid(UUID tenantId, Plan plan, String mode, java.time.OffsetDateTime periodStart,
                                  java.time.OffsetDateTime periodEnd) {
        if (!"test".equals(mode) && !"live".equals(mode)) throw new IllegalArgumentException("mode must be test or live");
        List<UUID> ids = jdbc.queryForList("""
                INSERT INTO billing_subscriptions
                    (tenant_id, state, plan_code, interval, plan_version, mode, current_period_start, current_period_end)
                VALUES (?, 'active', ?, ?, ?, ?, ?, ?)
                ON CONFLICT (tenant_id) DO UPDATE
                   SET state = 'active', plan_code = EXCLUDED.plan_code, interval = EXCLUDED.interval,
                       plan_version = EXCLUDED.plan_version, mode = EXCLUDED.mode,
                       current_period_start = EXCLUDED.current_period_start,
                       current_period_end = EXCLUDED.current_period_end,
                       trial_ends_at = NULL, cancel_at_period_end = false, scheduled_plan_code = NULL,
                       scheduled_interval = NULL, past_due_since = NULL, updated_at = now()
                 WHERE billing_subscriptions.state IN ('free', 'trialing')
                RETURNING id
                """, UUID.class, tenantId, plan.code(), plan.interval(), plan.version(), mode, periodStart, periodEnd);
        return ids.isEmpty() ? null : ids.get(0);
    }
}
