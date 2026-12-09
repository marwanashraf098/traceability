package com.traceability.billing;

import com.traceability.billing.recovery.BillingDowngrade;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Paid-start day (2026-12-09) — the pure date rules: {@link BillingLaunch#paidStartDeadline} = 03:00 Cairo the day after
 * the paid start date (DST-safe, built on the same 03:00 helper the past-due downgrade uses), and the deadline text.
 */
class PaidStartDayTest {

    static LocalDate d(String s) { return LocalDate.parse(s); }

    @Test
    void t1_deadline_isThreeAmCairo_theDayAfter() {
        // 10 Dec cohort: Friday 11 Dec 03:00 Cairo (EET, +02) = 01:00 UTC
        assertThat(BillingLaunch.paidStartDeadline(Instant.parse("2026-10-15T09:00:00Z")))
            .isEqualTo(Instant.parse("2026-12-11T01:00:00Z"));
        // signup 1 Dec 00:10 Cairo → paid start 15 Dec → 16 Dec 03:00 Cairo
        assertThat(BillingLaunch.paidStartDeadline(Instant.parse("2026-11-30T22:10:00Z")))
            .isEqualTo(Instant.parse("2026-12-16T01:00:00Z"));
        // trials are untouched: still 00:00 of the paid start date
        assertThat(BillingLaunch.trialEndsAt(Instant.parse("2026-10-15T09:00:00Z")))
            .isEqualTo(Instant.parse("2026-12-09T22:00:00Z"));
    }

    @Test
    void t2_deadline_dstSafe() {
        // Egypt springs forward at 00:00 on Fri 30 Apr 2027 (→ 01:00, +03): 03:00 that day = 00:00 UTC, not 01:00
        // ("D 00:00 + 27 h" would land on 04:00 local).
        assertThat(BillingLaunch.paidStartDeadline(d("2027-04-29"))).isEqualTo(Instant.parse("2027-04-30T00:00:00Z"));
        // and falls back at the end of Thu 28 Oct 2027: 03:00 on the 29th is +02 again = 01:00 UTC
        assertThat(BillingLaunch.paidStartDeadline(d("2027-10-28"))).isEqualTo(Instant.parse("2027-10-29T01:00:00Z"));
        // signup 15 Apr 2027 → paid start 29 Apr → the spring-forward deadline
        assertThat(BillingLaunch.paidStartDeadline(Instant.parse("2027-04-15T10:00:00Z")))
            .isEqualTo(Instant.parse("2027-04-30T00:00:00Z"));
    }

    @Test
    void t3_oneHelper_theDowngradeTimeIsUnchanged() {
        assertThat(BillingDowngrade.AT).isEqualTo(BillingLaunch.FREE_MOVE_TIME);
        // declined at the 10:00 run (Cairo) → that night 03:00
        assertThat(BillingDowngrade.downgradeAt(Instant.parse("2026-12-03T08:00:00Z"), Duration.ofHours(6)))
            .isEqualTo(Instant.parse("2026-12-04T01:00:00Z"));
        // settled 23:30 Cairo → not that night (only 3.5 h) → the night after
        assertThat(BillingDowngrade.downgradeAt(Instant.parse("2026-12-03T21:30:00Z"), Duration.ofHours(6)))
            .isEqualTo(Instant.parse("2026-12-05T01:00:00Z"));
    }

    @Test
    void t4_deadlineText() {
        Instant deadline = Instant.parse("2026-12-11T01:00:00Z");
        // 10 Dec 00:30 Cairo — 26.5 h away → the long form
        Instant early = Instant.parse("2026-12-09T22:30:00Z");
        assertThat(PaidStartDay.deadlineText(deadline, early, "en")).isEqualTo("3:00 AM (Cairo time) on Friday 11 December");
        assertThat(PaidStartDay.deadlineText(deadline, early, "ar"))
            .isEqualTo("الساعة 3:00 فجرًا (بتوقيت القاهرة) يوم الجمعة 11 ديسمبر");
        // 10 Dec 12:00 Cairo — 15 h away → "tonight"
        Instant noon = Instant.parse("2026-12-10T10:00:00Z");
        assertThat(PaidStartDay.deadlineText(deadline, noon, "en")).isEqualTo("tonight at 3:00 AM (Cairo time)");
        assertThat(PaidStartDay.deadlineText(deadline, noon, "ar")).isEqualTo("الساعة 3:00 فجرًا الليلة (بتوقيت القاهرة)");
        assertThat(PaidStartDay.deadlineText(deadline, noon, "ar")).doesNotContainPattern("[٠-٩]");   // Latin digits
    }
}
