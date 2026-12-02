package com.traceability.billing;

/**
 * Kashier billing — THE "which subscriptions are due for a renewal charge" predicate (S4 laid it down; S5's
 * {@code BillingRenewalJob} is its caller). It always carries the running Kashier mode: a subscription whose card was
 * saved in TEST mode is never picked by a LIVE run, and the other way round — a test card is never charged with live
 * keys. ({@code BillingFirstPaymentHttpAppUserTest.m1}.) Never write a renewal query without {@code mode = ?}.
 *
 * <p>S5 (approved 2026-12-02): {@code active} ONLY — a {@code past_due} subscription (its renewal was declined) is never
 * charged again automatically (S6 does Free-at-3AM and "Pay now"). The cutoff is exclusive: the job passes the start of
 * TOMORROW in Cairo ({@link BillingPeriods#dueCutoff}), so "due" = the period ends on today's Cairo date or earlier.
 */
public final class BillingRenewals {

    private BillingRenewals() {}

    /** Parameters: 1 = mode ('test' | 'live'), 2 = cutoff instant (exclusive). Owner pool (cross-tenant ids only). */
    public static final String DUE_SQL = """
            SELECT id, tenant_id
              FROM billing_subscriptions
             WHERE state = 'active'
               AND mode = ?
               AND current_period_end < ?
             ORDER BY current_period_end, id
            """;
}
