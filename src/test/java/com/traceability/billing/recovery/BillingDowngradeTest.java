package com.traceability.billing.recovery;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** Kashier S6a — the first 03:00 Africa/Cairo at least 6 h after past_due_since (Cairo is UTC+2 in December). */
class BillingDowngradeTest {

    static final Duration SIX = Duration.ofHours(6);

    @Test
    void d1_declinedAtTheTenOClockRun_movesTheSameNight() {
        // 10:00 Cairo 2 Dec → 03:00 Cairo 3 Dec
        assertThat(BillingDowngrade.downgradeAt(Instant.parse("2026-12-02T08:00:00Z"), SIX))
            .isEqualTo(Instant.parse("2026-12-03T01:00:00Z"));
    }

    @Test
    void d2_exactlySixHoursBefore_movesAt03() {
        // 21:00 Cairo → +6 h = 03:00 exactly → that 03:00
        assertThat(BillingDowngrade.downgradeAt(Instant.parse("2026-12-02T19:00:00Z"), SIX))
            .isEqualTo(Instant.parse("2026-12-03T01:00:00Z"));
    }

    @Test
    void d3_lessThanSixHoursBefore03_movesTheNightAfter() {
        // 23:30 Cairo → +6 h = 05:30 → the next 03:00 is 4 Dec
        assertThat(BillingDowngrade.downgradeAt(Instant.parse("2026-12-02T21:30:00Z"), SIX))
            .isEqualTo(Instant.parse("2026-12-04T01:00:00Z"));
        // 21:00:01 Cairo → one second past the boundary → the night after
        assertThat(BillingDowngrade.downgradeAt(Instant.parse("2026-12-02T19:00:01Z"), SIX))
            .isEqualTo(Instant.parse("2026-12-04T01:00:00Z"));
    }

    @Test
    void d4_summerTime_isStill03Local() {
        // Egypt summer time (UTC+3): 10:00 Cairo 2 Jul = 07:00Z → 03:00 Cairo 3 Jul = 00:00Z
        assertThat(BillingDowngrade.downgradeAt(Instant.parse("2026-07-02T07:00:00Z"), SIX))
            .isEqualTo(Instant.parse("2026-07-03T00:00:00Z"));
    }
}
