package com.traceability.admin.billing;

import com.traceability.admin.billing.BillingFixtures.C;
import com.traceability.admin.billing.BillingFixtures.S;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Super admin A5a — the Subscriptions tiles, pure. MRR = monthly + yearly / 12 of ACTIVE live subscriptions (the
 * subscription's own price, VAT-inclusive as stored), trial / free / past due = 0, test mode apart, test-flagged
 * merchants out of every tile; paid this month only for this Cairo month; paid start + billing day from the signup.
 *
 * <p>Revert checks (2026-12-07, each red, then restored): yearly / 12 → yearly (m1 red); trialing counted in MRR
 * (m1 red); the test-flag skip removed (t1 red); the month check on paid-this-month removed (t1 red).
 */
class SubscriptionsSummaryTest {

    static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

    static SubscriptionsService.Entry e(String created, C c, boolean test) {
        return new SubscriptionsService.Entry(UUID.randomUUID(), "M", Instant.parse(created), test, NOW,
                c == null ? null : c.build(), null);
    }

    @Test
    void m1_mrrMath() {
        assertThat(SubscriptionsService.mrrMinor(new S().plan("plus", "month", 99_900).build())).isEqualTo(99_900);
        assertThat(SubscriptionsService.mrrMinor(new S().plan("plus", "year", 999_000).build())).isEqualTo(83_250);
        assertThat(SubscriptionsService.mrrMinor(new S().plan("pro", "year", 1_199_000).build())).isEqualTo(99_916);
        assertThat(SubscriptionsService.mrrMinor(new S().plan("max", "year", 2_499_000).build())).isEqualTo(208_250);
        assertThat(SubscriptionsService.mrrMinor(new S().state("free").plan("free", "month", 0).build())).isZero();
        assertThat(SubscriptionsService.mrrMinor(new S().state("trialing").plan("max", "month", 249_900).build())).isZero();
        assertThat(SubscriptionsService.mrrMinor(new S().pastDue(NOW).build())).isZero();
        assertThat(SubscriptionsService.mrrMinor(null)).isZero();
    }

    @Test
    void t1_tiles() {
        List<SubscriptionsService.Entry> entries = List.of(
                e("2026-11-01T10:00:00Z", new C().sub(new S().plan("plus", "month", 99_900)).paid("2026-12", 99_900, 0)
                        .failed(1, 0), false),
                e("2026-11-01T10:00:00Z", new C().sub(new S().plan("pro", "year", 1_199_000)).paid("2026-11", 1_199_000, 0),
                        false),
                e("2026-11-01T10:00:00Z", new C().sub(new S().plan("plus", "month", 99_900).mode("test"))
                        .paid("2026-12", 0, 99_900), false),
                e("2026-11-27T10:00:00Z", new C().sub(new S().state("trialing").plan("max", "month", 249_900)
                        .trialEnds(Instant.parse("2026-12-08T22:00:00Z"))), false),
                e("2026-11-01T10:00:00Z", new C().sub(new S().state("free").plan("free", "month", 0)
                        .downgraded(NOW)), false),
                e("2026-11-01T10:00:00Z", new C().sub(new S().state("free").plan("free", "month", 0)
                        .cancelSource("owner")), false),
                e("2026-11-30T10:00:00Z", new C(), false),                              // no subscription, paid start 14 Dec
                e("2026-11-01T10:00:00Z", null, false),                                 // not computed yet
                e("2026-11-01T10:00:00Z", new C().sub(new S().plan("max", "month", 249_900)).paid("2026-12", 249_900, 0)
                        .failed(5, 0), true));                                           // test account: left out

        Map<String, Object> s = SubscriptionsService.summarize(entries, NOW);
        assertThat(s.get("mrrMinor")).isEqualTo(99_900L + 99_916L);
        assertThat(s.get("mrrTestMinor")).isEqualTo(99_900L);
        assertThat(s.get("paidThisMonthMinor")).isEqualTo(99_900L);   // the pro yearly paid in November: not this month
        assertThat(s.get("paidThisMonthTestMinor")).isEqualTo(99_900L);
        assertThat(s.get("failedCharges7d")).isEqualTo(1L);
        assertThat(s.get("trialsEnding7d")).isEqualTo(1L);
        assertThat(s.get("byPlan")).isEqualTo(Map.of("free", 2L, "plus", 2L, "pro", 1L, "max", 1L, "none", 1L));
        assertThat(s.get("byStatus")).isEqualTo(Map.of("trialing", 1L, "active", 3L, "past_due", 0L,
                "failed_to_free", 1L, "cancelled", 1L, "free", 0L, "none", 1L));
        assertThat(s.get("computing")).isEqualTo(1L);
        assertThat(s.get("testFlagged")).isEqualTo(1L);
        // Paid start = max(10 Dec, signup + 14): 1 Nov → 10 Dec (billing day); 27 Nov → 11 Dec; 30 Nov → 14 Dec (> 7 days).
        assertThat(s.get("billingDayMerchants")).isEqualTo(6L);
        assertThat(s.get("paidStartNext7d")).isEqualTo(7L);
        assertThat(s.get("upcomingPaidStarts")).isEqualTo(Map.of("2026-12-10", 6L, "2026-12-11", 1L, "2026-12-14", 1L));
    }

    @Test
    void s1_statusWords() {
        assertThat(SubscriptionsService.status(null)).isEqualTo("none");
        assertThat(SubscriptionsService.status(new S().state("free").build())).isEqualTo("free");
        assertThat(SubscriptionsService.status(new S().state("free").downgraded(NOW).build())).isEqualTo("failed_to_free");
        assertThat(SubscriptionsService.status(new S().state("free").downgraded(NOW).cancelSource("owner").build()))
                .isEqualTo("cancelled");
        assertThat(SubscriptionsService.status(new S().pastDue(NOW).build())).isEqualTo("past_due");
    }
}
