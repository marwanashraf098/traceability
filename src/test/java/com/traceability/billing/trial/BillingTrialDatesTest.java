package com.traceability.billing.trial;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.billing.BillingLaunch;
import com.traceability.billing.recovery.BillingNoticeEmail;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZonedDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Kashier S8 — the trial's end is THE paid start date at 00:00 Cairo ({@link BillingLaunch#trialEndsAt}), the reminder
 * thresholds and the bar's return days. Pure — no database.
 *
 * Revert check (docs/PROGRESS.md, Kashier S8): trialEndsAt computed as signup + 14 days instead of from
 * paidStartDate → t1 / t2 red.
 */
class BillingTrialDatesTest {

    @Test
    void t1_trialEnd_isPaidStartDate_atCairoMidnight_forEverySignupDay() {
        for (int d = 0; d < 60; d++) {
            Instant signup = Instant.parse("2026-11-20T21:30:00Z").plusSeconds(86_400L * d);
            LocalDate paid = BillingLaunch.paidStartDate(signup);
            ZonedDateTime end = BillingLaunch.trialEndsAt(signup).atZone(BillingLaunch.CAIRO);
            assertThat(end.toLocalDate()).isEqualTo(paid);
            assertThat(end.getHour()).isZero();
            assertThat(end.getMinute()).isZero();
        }
    }

    @Test
    void t2_boundary_26Nov_vs_27Nov_cairo() {
        // 26 Nov 23:59 Cairo (21:59Z) → paid start 10 Dec (the launch); 27 Nov 00:00 Cairo (22:00Z on 26 Nov) → 11 Dec.
        assertThat(BillingLaunch.paidStartDate(Instant.parse("2026-11-26T21:59:00Z"))).isEqualTo(LocalDate.of(2026, 12, 10));
        assertThat(BillingLaunch.paidStartDate(Instant.parse("2026-11-26T22:00:00Z"))).isEqualTo(LocalDate.of(2026, 12, 11));
        // Cairo is UTC+2 in December: 10 Dec 00:00 Cairo = 9 Dec 22:00Z.
        assertThat(BillingLaunch.trialEndsAt(Instant.parse("2026-11-01T10:00:00Z")))
            .isEqualTo(Instant.parse("2026-12-09T22:00:00Z"));
    }

    @Test
    void t3_dstSpringForward_endIsStillTheStartOfThatDay() {
        // Egypt moves clocks forward at local midnight on the last Friday of April (2027-04-30): 00:00 doesn't exist,
        // the start of the day is 01:00 local — still that date.
        Instant signup = Instant.parse("2027-04-16T08:00:00Z");   // + 14 = 30 Apr
        ZonedDateTime end = BillingLaunch.trialEndsAt(signup).atZone(BillingLaunch.CAIRO);
        assertThat(end.toLocalDate()).isEqualTo(LocalDate.of(2027, 4, 30));
        assertThat(BillingLaunch.paidStartDate(signup)).isEqualTo(LocalDate.of(2027, 4, 30));
    }

    @Test
    void r1_reminderThreshold_smallestOf7_3_1_atOrAboveDaysLeft() {
        assertThat(BillingTrialReminderService.threshold(14)).isNull();
        assertThat(BillingTrialReminderService.threshold(8)).isNull();
        assertThat(BillingTrialReminderService.threshold(7)).isEqualTo(7);
        assertThat(BillingTrialReminderService.threshold(4)).isEqualTo(7);
        assertThat(BillingTrialReminderService.threshold(3)).isEqualTo(3);
        assertThat(BillingTrialReminderService.threshold(2)).isEqualTo(3);   // never a late "7 days"
        assertThat(BillingTrialReminderService.threshold(1)).isEqualTo(1);
        assertThat(BillingTrialReminderService.threshold(0)).isNull();
    }

    @Test
    void b1_barReturnsOn7_3_1DaysBefore() {
        LocalDate paid = LocalDate.of(2026, 12, 19);
        assertThat(BillingTrials.showBar(paid, LocalDate.of(2026, 12, 6), null)).isTrue();
        // dismissed on the 6th: hidden until the 12th (7 days before)
        assertThat(BillingTrials.showBar(paid, LocalDate.of(2026, 12, 11), LocalDate.of(2026, 12, 6))).isFalse();
        assertThat(BillingTrials.showBar(paid, LocalDate.of(2026, 12, 12), LocalDate.of(2026, 12, 6))).isTrue();
        // dismissed again on the 12th: back on the 16th (3 days before), then the 18th (1 day before)
        assertThat(BillingTrials.showBar(paid, LocalDate.of(2026, 12, 15), LocalDate.of(2026, 12, 12))).isFalse();
        assertThat(BillingTrials.showBar(paid, LocalDate.of(2026, 12, 16), LocalDate.of(2026, 12, 12))).isTrue();
        assertThat(BillingTrials.showBar(paid, LocalDate.of(2026, 12, 17), LocalDate.of(2026, 12, 16))).isFalse();
        assertThat(BillingTrials.showBar(paid, LocalDate.of(2026, 12, 18), LocalDate.of(2026, 12, 16))).isTrue();
        assertThat(BillingTrials.showBar(paid, LocalDate.of(2026, 12, 19), null)).isFalse();
    }

    @Test
    void e1_trialEmails_arabicFirst_egyptianColloquial() throws Exception {
        ObjectMapper om = new ObjectMapper();
        BillingNoticeEmail.Rendered r = BillingNoticeEmail.render("trial_reminder",
            om.readTree("{\"paid_start_date\":\"2026-12-19\",\"last_day\":\"2026-12-18\",\"days_left\":3}"),
            false, Instant.parse("2026-12-15T08:00:00Z"), "https://app.example/settings?tab=billing");
        assertThat(r.subject()).isEqualTo("تجربتك المجانية لباقة Max قربت تخلص / Your free Max trial is ending soon");
        assertThat(r.html()).contains("تجربتك المجانية لباقة Max شغالة لحد آخر يوم 18 ديسمبر 2026.")
            .contains("من 19 ديسمبر 2026 هتتحول للباقة المجانية إلا لو اخترت باقة.")
            .contains("Your free Max trial runs until the end of 18 December 2026.");
        assertThat(r.html().indexOf("شغالة لحد")).isLessThan(r.html().indexOf("runs until the end"));

        BillingNoticeEmail.Rendered e = BillingNoticeEmail.render("trial_ended",
            om.readTree("{\"paid_start_date\":\"2026-12-19\"}"), false, Instant.parse("2026-12-19T08:00:00Z"),
            "https://app.example/settings?tab=billing");
        assertThat(e.subject()).startsWith("تجربتك المجانية خلصت — حسابك دلوقتي على الباقة المجانية / ");
        assertThat(e.html()).contains("تجربتك المجانية لباقة Max خلصت، وحسابك دلوقتي على الباقة المجانية.");
    }
}
