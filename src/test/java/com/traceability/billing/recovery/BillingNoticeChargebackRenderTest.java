package com.traceability.billing.recovery;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 2026-12-05 prod: the chargeback "payment_failed" notice (tenant B) never went out (Resend quota). Rendered here with
 * the EXACT payload BillingChargebackOpsController builds (reason chargeback, plan, interval, amount, downgrade_at,
 * card) to confirm what the owner will get when the sweep resends it.
 */
class BillingNoticeChargebackRenderTest {

    static ObjectNode chargebackPayload() {
        ObjectNode p = new ObjectMapper().createObjectNode();
        p.put("reason", "chargeback");
        p.put("plan_code", "plus");
        p.put("interval", "month");
        p.put("amount_minor", 99_900L);
        p.put("downgrade_at", "2026-12-06T01:00:00Z");   // 03:00 Cairo, Sunday 6 December
        p.put("card_brand", "Visa");
        p.put("card_last4", "1019");
        return p;
    }

    @Test
    void c1_chargeback_rendersTheChargebackCopy_noPayNowButton_theDowngradeTime() {
        Instant now = Instant.parse("2026-12-05T21:20:10Z");   // 23:20 Cairo, when it failed
        BillingNoticeEmail.Rendered m = BillingNoticeEmail.render("payment_failed", chargebackPayload(), true, now,
                "https://app.example.test/settings?tab=billing");
        assertThat(m.subject()).startsWith("[TEST] ").contains("We couldn't collect your Traced payment")
                .doesNotContain("renew");
        String h = m.html();
        assertThat(h).contains("Payment not collected")
                .contains("Your last Traced payment was reversed by your bank")
                .contains("Contact us to settle the payment.")
                .contains("tonight at 3:00 AM (Cairo time), Sunday 6 December")
                .contains("Traced Plus")
                .contains("EGP 999.00")
                .contains("Visa •••• 1019")
                .contains("لم يتم تحصيل الدفعة")
                .contains("تم استرجاع دفعتك الأخيرة")
                .doesNotContain("Pay now")
                .doesNotContain("ادفع الآن")
                .doesNotContain("declined the charge")
                .doesNotContain("null");
    }

    @Test
    void c2_aDeclinedRenewal_keepsItsOwnCopy() {
        ObjectNode p = chargebackPayload();
        p.remove("reason");
        BillingNoticeEmail.Rendered m = BillingNoticeEmail.render("payment_failed", p, false,
                Instant.parse("2026-12-05T21:20:10Z"), "https://app.example.test/settings?tab=billing");
        assertThat(m.subject()).contains("We couldn't renew your Traced subscription");
        assertThat(m.html()).contains("Renewal failed").contains("Pay now").doesNotContain("reversed by your bank");
    }
}
