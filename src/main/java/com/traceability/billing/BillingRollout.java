package com.traceability.billing;

import com.traceability.demo.DemoSeeder;
import com.traceability.integrations.bosta.CourierSimulation;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Kashier billing — the ONE answer to "is billing on for this tenant?". On when {@code traced.billing.enabled} is
 * true (every tenant) OR the tenant is listed in {@code traced.billing.tenants} ({@code TRACED_BILLING_TENANTS},
 * comma-separated tenant ids) — AND the tenant is a real merchant. Default: off for everyone. Never read the flag
 * directly — ask this.
 *
 * <p><b>Never on</b>, whatever the flag or list says, for the public demo tenant ({@code tenants.is_demo}, or
 * {@link DemoSeeder#DEMO_TENANT_ID}) or a simulated-courier review tenant (a {@code tenant_courier_simulation} row,
 * {@link CourierSimulation#isSimulated}). Fails closed: the check runs on the app pool inside the caller's transaction
 * with TenantContext = {@code tenantId}; if the tenant's own row isn't visible (no / another tenant context, RLS), the
 * answer is off.
 *
 * <p><b>Exempt</b> (2026-12-10): a tenant listed in {@code traced.billing.exempt-tenants}
 * ({@code TRACED_BILLING_EXEMPT_TENANTS}) is never on and never "included" ({@link #includedTenant}) — exactly like
 * the demo tenant: unlimited entitlements, no announcement / paid-start day / trial / plan bars, skipped by every
 * billing job, its subscription row (if any) left untouched. Billing endpoints answer 409 BILLING_EXEMPT
 * ({@code BillingEndpointsOffFilter}); /me carries {@code billingExempt} for its owner. Removing it from the list
 * returns it to normal billing at once (a row-less tenant: its paid start rule applies from that moment).
 *
 * <p>An entry that isn't a tenant id stops startup (a typo must not silently leave a store off).
 * S1: no caller yet except tests.
 */
@Component
public class BillingRollout {

    /** Is this tenant a real merchant (visible, not demo, not simulated)? */
    interface TenantCheck {
        boolean realMerchant(UUID tenantId);
    }

    /** TRACED_BILLING_EXEMPT_TENANTS — static because {@link #includedTenant} is (set by the Spring bean only). */
    private static volatile Set<UUID> exempt = Set.of();

    private final boolean everyone;
    private final Set<UUID> tenants;
    private final TenantCheck check;

    @Autowired
    public BillingRollout(@Value("${traced.billing.enabled:false}") boolean everyone,
                          @Value("${traced.billing.tenants:}") String tenants,
                          @Value("${traced.billing.exempt-tenants:}") String exemptTenants,
                          JdbcTemplate jdbc) {
        this(everyone, tenants, id -> realMerchant(jdbc, id));
        exempt = parse(exemptTenants, "TRACED_BILLING_EXEMPT_TENANTS");
        org.slf4j.LoggerFactory.getLogger(BillingRollout.class)
            .info("Billing exempt tenants: {}", exempt.size());   // a count only — never the ids
    }

    /** Tests / callers without an exemption list (leaves the process-wide list as it is). */
    public BillingRollout(boolean everyone, String tenants, JdbcTemplate jdbc) {
        this(everyone, tenants, id -> realMerchant(jdbc, id));
    }

    /** Is this tenant on the billing exemption list (TRACED_BILLING_EXEMPT_TENANTS)? */
    public static boolean exempt(UUID tenantId) {
        return tenantId != null && exempt.contains(tenantId);
    }

    BillingRollout(boolean everyone, String tenants, TenantCheck check) {
        this.everyone = everyone;
        this.tenants = parse(tenants);
        this.check = check;
    }

    /** On for this tenant. Null, demo, simulated-courier (review) or not-visible tenants are never on. */
    public boolean on(UUID tenantId) {
        if (tenantId == null || DemoSeeder.DEMO_TENANT_ID.equals(tenantId) || exempt(tenantId)) return false;
        if (!everyone && !tenants.contains(tenantId)) return false;
        return check.realMerchant(tenantId);
    }

    /**
     * The ONE "real merchant" rule, also used outside billing's rollout (the paid plans announcement, BillingLaunch):
     * false for a null id, the public demo tenant ({@code is_demo} or {@link DemoSeeder#DEMO_TENANT_ID}), a
     * simulated-courier review tenant, or a tenant whose row isn't visible in the caller's transaction (fails closed).
     */
    public static boolean includedTenant(JdbcTemplate jdbc, UUID tenantId) {
        if (tenantId == null || DemoSeeder.DEMO_TENANT_ID.equals(tenantId) || exempt(tenantId)) return false;
        return realMerchant(jdbc, tenantId);
    }

    static boolean realMerchant(JdbcTemplate jdbc, UUID tenantId) {
        List<Boolean> demo = jdbc.queryForList("SELECT is_demo FROM tenants WHERE id = ?", Boolean.class, tenantId);
        if (demo.size() != 1 || !Boolean.FALSE.equals(demo.get(0))) return false;   // not visible, or demo
        return !CourierSimulation.isSimulated(jdbc, tenantId);
    }

    static Set<UUID> parse(String raw) {
        return parse(raw, "TRACED_BILLING_TENANTS");
    }

    static Set<UUID> parse(String raw, String variable) {
        if (raw == null || raw.isBlank()) return Set.of();
        Set<UUID> out = new LinkedHashSet<>();
        for (String part : raw.split(",")) {
            String s = part.strip();
            if (s.isEmpty()) continue;
            try {
                if (s.length() != 36) throw new IllegalArgumentException();
                out.add(UUID.fromString(s));
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException(
                    variable + " has an entry that isn't a tenant id (entry " + (out.size() + 1) + ")");
            }
        }
        return Collections.unmodifiableSet(out);
    }
}
