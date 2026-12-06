package com.traceability.admin.platform;

import com.traceability.admin.AdminDb;
import com.traceability.tenancy.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

/**
 * Super admin A3 — THE cross-tenant loop of the panel's list views (Merchants, Health, Stock sync). Tenant ids come from
 * hatch #18's {@code admin_tenant_list()} on the admin pool (traced_admin); each tenant's facts are then read by the
 * caller's function under {@code TenantContext.runAs(tenant)} — on app_user with normal RLS, never a hatch. The
 * function must open its own read-only transaction and set {@link #STATEMENT_TIMEOUT_SQL} in it.
 *
 * <p>Bounded: at most {@link #MAX_TENANTS} tenants and {@link #BUDGET} in total; a tenant whose read fails (timeout,
 * RLS, anything) or that is past the budget comes back as {@link Result#unavailable()} — one row says "unavailable",
 * the page never fails. Failures are logged with the tenant id and the exception class only.
 */
@Component
public class AdminTenantLoop {

    private static final Logger log = LoggerFactory.getLogger(AdminTenantLoop.class);

    /** Per tenant, set in the reading transaction (SET LOCAL — the pool's connection keeps its own default). */
    public static final String STATEMENT_TIMEOUT_SQL = "SET LOCAL statement_timeout = '5s'";
    public static final int MAX_TENANTS = 1000;
    public static final Duration BUDGET = Duration.ofSeconds(45);

    private final AdminDb db;

    public AdminTenantLoop(AdminDb db) {
        this.db = db;
    }

    public record Tenant(UUID id, String name, Instant createdAt) {}

    /** One tenant's outcome: the value, or unavailable (value null). */
    public record Result<T>(Tenant tenant, T value) {
        public boolean unavailable() {
            return value == null;
        }
    }

    /** Every tenant (hatch #18), oldest first. */
    public List<Tenant> tenants() {
        return db.jdbc().query("SELECT id, name, created_at FROM admin_tenant_list() LIMIT " + MAX_TENANTS,
                (rs, i) -> new Tenant(rs.getObject("id", UUID.class), rs.getString("name"),
                        rs.getTimestamp("created_at") == null ? null : rs.getTimestamp("created_at").toInstant()));
    }

    public <T> List<Result<T>> forEach(List<Tenant> tenants, String what, Function<UUID, T> read) {
        Instant deadline = Instant.now().plus(BUDGET);
        List<Result<T>> out = new ArrayList<>(tenants.size());
        int failed = 0, skipped = 0;
        long loop0 = System.nanoTime();
        AdminTimings.drain();
        List<long[]> perTenant = new ArrayList<>();
        List<UUID> ids = new ArrayList<>();
        for (Tenant t : tenants) {
            if (Instant.now().isAfter(deadline)) {
                out.add(new Result<>(t, null));
                skipped++;
                continue;
            }
            T v = null;
            long t0 = System.nanoTime();
            try {
                v = TenantContext.runAs(t.id(), () -> read.apply(t.id()));
            } catch (RuntimeException e) {
                failed++;
                log.warn("admin {} read unavailable tenant={} ({})", what, t.id(), e.getClass().getSimpleName());
            }
            long ms = AdminTimings.ms(t0);
            perTenant.add(new long[] {ms, ids.size()});
            ids.add(t.id());
            if (log.isDebugEnabled()) log.debug("admin {} timing tenant={} ms={}", what, t.id(), ms);
            out.add(new Result<>(t, v));
        }
        perTenant.sort((a, b) -> Long.compare(b[0], a[0]));
        StringBuilder slow = new StringBuilder();
        for (int i = 0; i < Math.min(3, perTenant.size()); i++) {
            slow.append(i == 0 ? "" : ",").append(ids.get((int) perTenant.get(i)[1])).append('=').append(perTenant.get(i)[0]);
        }
        log.info("admin {} timing loop tenants={} ms={} slowest=[{}] groups={}", what, tenants.size(),
                AdminTimings.ms(loop0), slow, AdminTimings.drain());
        if (skipped > 0) log.warn("admin {} read: {} tenants past the {} s budget", what, skipped, BUDGET.toSeconds());
        if (failed > 0) log.info("admin {} read: {} of {} tenants unavailable", what, failed, tenants.size());
        return out;
    }
}
