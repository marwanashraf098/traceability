package com.traceability.billing;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * BillingLaunch.paidStartDate = max(2026-12-10, signup date in Africa/Cairo + 14 days) — the approved examples and the
 * Cairo date boundaries (a signup at 00:30 Cairo is still that Cairo day even though it is the day before in UTC).
 * Plus the top bar's dismiss / return-day rule (PaidPlansAnnouncement.showBar), which is pure date arithmetic.
 */
class BillingLaunchTest {

    static LocalDate d(String iso) { return LocalDate.parse(iso); }

    @Test
    void examples_fromTheApproval() {
        // signed up in October → 10 Dec
        assertThat(BillingLaunch.paidStartDate(Instant.parse("2026-10-15T09:00:00Z"))).isEqualTo(d("2026-12-10"));
        // signed up 1 Dec → 15 Dec
        assertThat(BillingLaunch.paidStartDate(Instant.parse("2026-12-01T10:00:00Z"))).isEqualTo(d("2026-12-15"));
        // signed up 8 Dec → 22 Dec
        assertThat(BillingLaunch.paidStartDate(Instant.parse("2026-12-08T10:00:00Z"))).isEqualTo(d("2026-12-22"));
        // exactly 14 days before the launch → the launch day itself
        assertThat(BillingLaunch.paidStartDate(Instant.parse("2026-11-26T10:00:00Z"))).isEqualTo(d("2026-12-10"));
        // a year before → still the launch day
        assertThat(BillingLaunch.paidStartDate(Instant.parse("2025-06-01T10:00:00Z"))).isEqualTo(d("2026-12-10"));
    }

    @Test
    void cairoBoundaries_neverUtc() {
        // 26 Nov 23:59:59 Cairo (21:59:59 UTC) → signup day 26 Nov → 10 Dec
        assertThat(BillingLaunch.paidStartDate(Instant.parse("2026-11-26T21:59:59Z"))).isEqualTo(d("2026-12-10"));
        // 27 Nov 00:30 Cairo = 26 Nov 22:30 UTC → signup day 27 Nov (Cairo) → 11 Dec; in UTC it would be 10 Dec
        assertThat(BillingLaunch.paidStartDate(Instant.parse("2026-11-26T22:30:00Z"))).isEqualTo(d("2026-12-11"));
        // 1 Dec 00:10 Cairo = 30 Nov 22:10 UTC → 15 Dec (UTC would say 14 Dec)
        assertThat(BillingLaunch.paidStartDate(Instant.parse("2026-11-30T22:10:00Z"))).isEqualTo(d("2026-12-15"));
    }

    @Test
    void today_isTheCairoDate_whateverTheClockZone() {
        Clock utc = Clock.fixed(Instant.parse("2026-12-09T22:30:00Z"), ZoneOffset.UTC);   // 10 Dec 00:30 Cairo
        assertThat(BillingLaunch.today(utc)).isEqualTo(d("2026-12-10"));
        Clock utc2 = Clock.fixed(Instant.parse("2026-12-10T21:59:00Z"), ZoneOffset.UTC);  // 10 Dec 23:59 Cairo
        assertThat(BillingLaunch.today(utc2)).isEqualTo(d("2026-12-10"));
    }

    @Test
    void bar_dismissAndReturnDays() {
        LocalDate date = d("2026-12-10");
        // never dismissed → shown up to the day BEFORE the date; never on the date itself (paid-start day,
        // 2026-12-09: PaidStartDay's bar takes over) nor after
        assertThat(PaidPlansAnnouncement.showBar(date, d("2026-12-02"), null)).isTrue();
        assertThat(PaidPlansAnnouncement.showBar(date, d("2026-12-09"), null)).isTrue();
        assertThat(PaidPlansAnnouncement.showBar(date, d("2026-12-10"), null)).isFalse();
        assertThat(PaidPlansAnnouncement.showBar(date, d("2026-12-11"), null)).isFalse();
        // dismissed 2 Dec → hidden until 7 Dec (3 days before)
        assertThat(PaidPlansAnnouncement.showBar(date, d("2026-12-02"), d("2026-12-02"))).isFalse();
        assertThat(PaidPlansAnnouncement.showBar(date, d("2026-12-06"), d("2026-12-02"))).isFalse();
        assertThat(PaidPlansAnnouncement.showBar(date, d("2026-12-07"), d("2026-12-02"))).isTrue();
        assertThat(PaidPlansAnnouncement.showBar(date, d("2026-12-09"), d("2026-12-02"))).isTrue();
        // dismissed again on 7 Dec → hidden 7–8 Dec, back on 9 Dec (the day before)
        assertThat(PaidPlansAnnouncement.showBar(date, d("2026-12-07"), d("2026-12-07"))).isFalse();
        assertThat(PaidPlansAnnouncement.showBar(date, d("2026-12-08"), d("2026-12-07"))).isFalse();
        assertThat(PaidPlansAnnouncement.showBar(date, d("2026-12-09"), d("2026-12-07"))).isTrue();
        // dismissed on 8 Dec → back on 9 Dec
        assertThat(PaidPlansAnnouncement.showBar(date, d("2026-12-09"), d("2026-12-08"))).isTrue();
        // dismissed on 9 Dec → gone for good (no return day left; the date itself is not one)
        assertThat(PaidPlansAnnouncement.showBar(date, d("2026-12-09"), d("2026-12-09"))).isFalse();
        assertThat(PaidPlansAnnouncement.showBar(date, d("2026-12-10"), d("2026-12-09"))).isFalse();
    }
}
