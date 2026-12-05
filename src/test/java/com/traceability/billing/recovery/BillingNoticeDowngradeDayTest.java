package com.traceability.billing.recovery;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The email names the calendar day the 03:00 Cairo downgrade falls on — the same day the past-due bar / panel name
 * (frontend billingDowngradeDay.test.tsx pins the same instants). downgrade_at 2026-12-07T01:00:00Z = 03:00 Cairo on
 * Monday 7 December.
 *
 * Revert check: format {@code now} instead of {@code at} in BillingNoticeEmail.downgradeEn / downgradeAr → red.
 */
class BillingNoticeDowngradeDayTest {

    static final Instant AT = Instant.parse("2026-12-07T01:00:00Z");
    static final Instant EARLY = Instant.parse("2026-12-05T21:20:00Z");   // Sat 23:20 Cairo, 27 h 40 min before
    static final Instant LATE = Instant.parse("2026-12-06T22:30:00Z");    // Mon 00:30 Cairo, 2 h 30 min before

    @Test
    void d1_exactStrings_bothClocks() {
        assertThat(BillingNoticeEmail.downgradeEn(AT, EARLY)).isEqualTo("at 3:00 AM (Cairo time) on Monday 7 December");
        assertThat(BillingNoticeEmail.downgradeEn(AT, LATE)).isEqualTo("tonight at 3:00 AM (Cairo time), Monday 7 December");
        assertThat(BillingNoticeEmail.downgradeAr(AT, EARLY)).startsWith("الساعة 3 الفجر (بتوقيت القاهرة) يوم ")
                .contains("الاثنين").contains("7 ديسمبر");
        assertThat(BillingNoticeEmail.downgradeAr(AT, LATE)).startsWith("الليلة الساعة 3 الفجر (بتوقيت القاهرة)، ")
                .contains("الاثنين").contains("7 ديسمبر");
    }

    @Test
    void d2_chargebackAndDeclineEmails_nameMonday7December() {
        for (boolean chargeback : new boolean[] {true, false}) {
            ObjectNode p = BillingNoticeChargebackRenderTest.chargebackPayload();
            p.put("downgrade_at", AT.toString());
            if (!chargeback) p.remove("reason");
            String early = BillingNoticeEmail.render("payment_failed", p, false, EARLY, "https://x.test/b").html();
            String late = BillingNoticeEmail.render("payment_failed", p, false, LATE, "https://x.test/b").html();
            assertThat(early).contains("at 3:00 AM (Cairo time) on Monday 7 December").doesNotContain("Sunday 6 December");
            assertThat(late).contains("tonight at 3:00 AM (Cairo time), Monday 7 December").doesNotContain("Sunday");
        }
    }
}
