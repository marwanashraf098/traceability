package com.traceability.billing;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;

/**
 * Kashier billing — the ONE answer to "is billing on for this tenant?". On when {@code traced.billing.enabled} is
 * true (every tenant) OR the tenant is listed in {@code traced.billing.tenants} ({@code TRACED_BILLING_TENANTS},
 * comma-separated tenant ids). Default: off for everyone. Never read the flag directly — ask this.
 *
 * <p>An entry that isn't a tenant id stops startup (a typo must not silently leave a store off).
 * S1: no caller yet except tests.
 */
@Component
public class BillingRollout {

    private final boolean everyone;
    private final Set<UUID> tenants;

    public BillingRollout(@Value("${traced.billing.enabled:false}") boolean everyone,
                          @Value("${traced.billing.tenants:}") String tenants) {
        this.everyone = everyone;
        this.tenants = parse(tenants);
    }

    /** On for this tenant. A null tenant is never on unless every tenant is. */
    public boolean on(UUID tenantId) {
        return everyone || (tenantId != null && tenants.contains(tenantId));
    }

    /** On for at least one tenant. */
    public boolean anyOn() {
        return everyone || !tenants.isEmpty();
    }

    static Set<UUID> parse(String raw) {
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
                    "TRACED_BILLING_TENANTS has an entry that isn't a tenant id (entry " + (out.size() + 1) + ")");
            }
        }
        return Collections.unmodifiableSet(out);
    }
}
