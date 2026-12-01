package com.traceability.billing;

/**
 * Kashier billing — THE "which subscriptions are due for a renewal charge" predicate (S4 lays it down; S5's renewal
 * job is its caller). It always carries the running Kashier mode: a subscription whose card was saved in TEST mode is
 * never picked by a LIVE run, and the other way round — a test card is never charged with live keys.
 * ({@code BillingFirstPaymentHttpAppUserTest.m1}.) Never write a renewal query without {@code mode = ?}.
 */
public final class BillingRenewals {

    private BillingRenewals() {}

    /** Parameters: 1 = mode ('test' | 'live'), 2 = as-of instant (timestamptz). Owner pool (cross-tenant) in S5. */
    public static final String DUE_SQL = """
            SELECT id, tenant_id
              FROM billing_subscriptions
             WHERE state IN ('active', 'past_due')
               AND mode = ?
               AND current_period_end <= ?
             ORDER BY current_period_end, id
            """;
}
