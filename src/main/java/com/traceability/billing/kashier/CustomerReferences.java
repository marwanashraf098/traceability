package com.traceability.billing.kashier;

import java.util.UUID;

/**
 * THE format of the Kashier {@code customer.reference} (S4, approved 2026-12-01): {@code "trcc-" + base32(tenantId)}
 * — the same RFC 4648 lowercase base32 as {@link MerchantOrderIds}, 31 characters. Deterministic: one per tenant, so
 * the same saved card always belongs to the same Kashier customer. Stored once per tenant and mode in
 * {@code billing_customers} (globally unique). Reveals no more than a merchantOrderId already does.
 */
public final class CustomerReferences {

    public static final String PREFIX = "trcc-";

    private CustomerReferences() {}

    public static String forTenant(UUID tenantId) {
        if (tenantId == null) throw new IllegalArgumentException("tenantId required");
        return PREFIX + MerchantOrderIds.encode(tenantId);
    }
}
