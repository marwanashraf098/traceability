package com.traceability.billing.receipt;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.traceability.billing.recovery.BillingNoticeEmail;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Change card — the emails: the 1.00 EGP card check's receipt reads "Card check" (no plan, no period), and the
 * card-expiring notice offers "Change your card" → the Payment method card only when the notice was queued with the
 * switch on ({@code can_change_card}); otherwise it is unchanged.
 */
class BillingChangeCardEmailTest {

    @Test
    void e1_cardCheckReceipt_saysCardCheck_noPlanNoPeriod() {
        Receipt r = new Receipt(UUID.randomUUID(), UUID.randomUUID(), BillingReceipts.number("test", 2026, 7), "test",
            "card_check", OffsetDateTime.parse("2026-12-06T10:00:00Z"), null, null, null, null, 100L, "EGP",
            "Mastercard", "4444", "TX-CU-1", "Store");
        BillingReceiptEmail.Rendered m = BillingReceiptEmail.render(r, "", "");
        assertThat(m.html()).contains("Traced · Card check").contains("Traced · فحص البطاقة").contains("4444")
            .doesNotContain("plan").doesNotContain("باقة");
        assertThat(m.subject()).startsWith("[TEST]");
    }

    @Test
    void e2_cardExpiring_changeYourCard_linksToThePaymentMethod_onlyWithTheFlag() {
        ObjectNode p = new ObjectMapper().createObjectNode();
        p.put("brand", "Visa");
        p.put("last4", "1019");
        p.put("exp_month", 11);
        p.put("exp_year", 2026);
        p.put("renewal_at", "2027-01-05T08:00:00Z");
        String url = "https://app.example.test/settings?tab=billing";

        BillingNoticeEmail.Rendered before = BillingNoticeEmail.render("card_expiring", p, false, Instant.now(), url);
        assertThat(before.html()).doesNotContain("Change your card").doesNotContain("#payment-method")
            .contains("pay with another card");

        p.put("can_change_card", true);
        BillingNoticeEmail.Rendered on = BillingNoticeEmail.render("card_expiring", p, false, Instant.now(), url);
        assertThat(on.html()).contains("Change your card").contains("غيّر بطاقتك")
            .contains("https://app.example.test/settings?tab=billing#payment-method");
        assertThat(on.subject()).isEqualTo(before.subject());
    }
}
