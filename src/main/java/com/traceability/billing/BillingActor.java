package com.traceability.billing;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;

/**
 * Super admin A5b — who made a billing change on the merchant's behalf. A billing method called from the admin panel
 * takes an {@code admin} actor: its ledger rows are {@code actor_type = 'admin'}, {@code actor_id} = the founder's admin
 * user id and {@code details.admin_run_id} = the admin action run — never a merchant user id (V294 CHECK
 * {@code billing_events_admin_actor}). The run id also makes every admin billing write idempotent:
 * {@link #alreadyApplied} answers whether a ledger row of that run already exists for the tenant.
 *
 * <p>Owners keep calling the existing {@code userId} methods; this record is only for the admin path.
 */
public record BillingActor(UUID adminUserId, UUID adminRunId) {

    public BillingActor {
        if (adminUserId == null || adminRunId == null) throw new IllegalArgumentException("admin actor needs both ids");
    }

    public static BillingActor admin(UUID adminUserId, UUID adminRunId) {
        return new BillingActor(adminUserId, adminRunId);
    }

    /** Adds the run and admin ids to a ledger / notice payload. */
    public ObjectNode stamp(ObjectNode details) {
        details.put("admin_run_id", adminRunId.toString());
        details.put("admin_user_id", adminUserId.toString());
        return details;
    }

    /** One {@code billing_events} row by this actor, in the caller's transaction + tenant context. */
    public void ledger(JdbcTemplate jdbc, UUID tenantId, UUID subscriptionId, String type, ObjectNode details) {
        jdbc.update("INSERT INTO billing_events (tenant_id, subscription_id, type, actor_type, actor_id, details) "
                + "VALUES (?, ?, ?, 'admin', ?, ?::jsonb)", tenantId, subscriptionId, type, adminUserId,
                stamp(details).toString());
    }

    /** True when a ledger row of this admin run already exists for the tenant (caller's transaction + tenant context). */
    public boolean alreadyApplied(JdbcTemplate jdbc, UUID tenantId) {
        return alreadyApplied(jdbc, tenantId, adminRunId);
    }

    public static boolean alreadyApplied(JdbcTemplate jdbc, UUID tenantId, UUID runId) {
        Boolean b = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM billing_events WHERE tenant_id = ? "
                + "AND actor_type = 'admin' AND details ->> 'admin_run_id' = ?)", Boolean.class, tenantId,
                runId.toString());
        return Boolean.TRUE.equals(b);
    }
}
