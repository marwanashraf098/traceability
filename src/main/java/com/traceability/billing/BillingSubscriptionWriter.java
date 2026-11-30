package com.traceability.billing;

import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Kashier billing — the ONLY writer of {@code billing_subscriptions} (V251). Every INSERT / UPDATE of that table
 * lives in this class; {@code BillingSchemaTest.w1} scans src/main/java and fails on a write anywhere else.
 *
 * <p>Not a bean: built from the caller's JdbcTemplate so it joins the caller's transaction and runs as app_user
 * under RLS (the ReturnRequestLifecycle pattern). S1: skeleton only, no methods and no callers — S2+ adds the state
 * transitions (trialing / active / past_due / free).
 */
public final class BillingSubscriptionWriter {

    @SuppressWarnings("unused") // used by the S2 transitions
    private final JdbcTemplate jdbc;

    public BillingSubscriptionWriter(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }
}
