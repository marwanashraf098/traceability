package com.traceability.billing;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/** Kashier S5 — the Cairo anchor calendar (month-end, leap year, Egypt's DST, never chained). */
class BillingPeriodsTest {

    static OffsetDateTime cairo(String local) {
        return LocalDateTime.parse(local).atZone(BillingPeriods.CAIRO).toOffsetDateTime();
    }

    static String local(OffsetDateTime t) {
        return t.atZoneSameInstant(BillingPeriods.CAIRO).toLocalDateTime().toString();
    }

    @Test
    void p1_monthEnd_clampsFromTheAnchor_neverDrifts() {
        OffsetDateTime anchor = cairo("2027-01-31T14:30");
        assertThat(local(BillingPeriods.boundary(anchor, "month", 1))).isEqualTo("2027-02-28T14:30");
        assertThat(local(BillingPeriods.boundary(anchor, "month", 2))).isEqualTo("2027-03-31T14:30");
        assertThat(local(BillingPeriods.boundary(anchor, "month", 3))).isEqualTo("2027-04-30T14:30");
        // Leap year.
        assertThat(local(BillingPeriods.boundary(cairo("2028-01-31T14:30"), "month", 1))).isEqualTo("2028-02-29T14:30");
        // nextBoundary from the clamped February end goes back to the 31st (no chaining).
        OffsetDateTime feb = BillingPeriods.boundary(anchor, "month", 1);
        assertThat(local(BillingPeriods.nextBoundary(anchor, "month", feb))).isEqualTo("2027-03-31T14:30");
    }

    @Test
    void p2_yearly_29Feb() {
        OffsetDateTime anchor = cairo("2028-02-29T09:00");
        assertThat(local(BillingPeriods.boundary(anchor, "year", 1))).isEqualTo("2029-02-28T09:00");
        assertThat(local(BillingPeriods.boundary(anchor, "year", 4))).isEqualTo("2032-02-29T09:00");
        assertThat(local(BillingPeriods.nextBoundary(anchor, "year", BillingPeriods.boundary(anchor, "year", 1))))
            .isEqualTo("2030-02-28T09:00");
    }

    @Test
    void p3_anchorDayIsTheCairoDate_notUtc() {
        // 2 Dec 01:43 Cairo = 1 Dec 23:43 UTC. The anchor day is the 2nd (Cairo), so the end is 2 Jan 01:43 Cairo.
        OffsetDateTime start = OffsetDateTime.parse("2026-12-01T23:43:00Z");
        assertThat(local(BillingPeriods.boundary(start, "month", 1))).isEqualTo("2027-01-02T01:43");
        // 31 Mar 01:00 Cairo (= 30 Mar 23:00 UTC) ends 30 Apr 01:00 Cairo — S4's UTC "+1 month" gave 1 May.
        assertThat(local(BillingPeriods.boundary(cairo("2027-03-31T01:00"), "month", 1))).isEqualTo("2027-04-30T01:00");
    }

    @Test
    void p4_dst_springForwardGap_andFallBackOverlap() {
        // Egypt 2027: clocks jump 00:00 → 01:00 on Fri 30 Apr; 00:00 → 23:00 (previous day) on Thu 28/29 Oct.
        OffsetDateTime anchor = cairo("2027-03-30T00:30");
        assertThat(local(BillingPeriods.boundary(anchor, "month", 1))).isEqualTo("2027-04-30T01:30");   // gap → +1 h
        assertThat(BillingPeriods.boundary(cairo("2027-09-28T23:30"), "month", 1).toInstant())
            .as("a repeated local time takes the earlier offset (+03:00)")
            .isEqualTo(Instant.parse("2027-10-28T20:30:00Z"));
        // Due cutoff = the start of tomorrow in Cairo; on the gap day midnight doesn't exist → 01:00.
        assertThat(local(BillingPeriods.dueCutoff(Instant.parse("2027-04-29T10:00:00Z")))).isEqualTo("2027-04-30T01:00");
        assertThat(local(BillingPeriods.dueCutoff(Instant.parse("2027-01-15T22:30:00Z")))).isEqualTo("2027-01-17T00:00");
        assertThat(local(BillingPeriods.dueCutoff(Instant.parse("2027-01-15T21:30:00Z")))).isEqualTo("2027-01-16T00:00");
    }
}
