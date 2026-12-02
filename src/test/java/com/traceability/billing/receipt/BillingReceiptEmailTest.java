package com.traceability.billing.receipt;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Kashier S5b — the receipt email (pure rendering), the number format, the VAT-note setting and a source scan that the
 * receipt package can never reach a card token / agreement id.
 */
class BillingReceiptEmailTest {

    static Receipt receipt(String mode, String kind, String billedTo, String brand, String last4) {
        return new Receipt(UUID.randomUUID(), UUID.randomUUID(), BillingReceipts.number(mode, 2026, 1), mode, kind,
            OffsetDateTime.parse("2026-12-02T08:30:00Z"), "plus", "month",
            OffsetDateTime.parse("2026-12-01T23:43:00Z"),   // 2 Dec 01:43 Cairo
            OffsetDateTime.parse("2027-01-01T23:43:00Z"),   // 2 Jan 01:43 Cairo (exclusive)
            99_900L, "EGP", brand, last4, "TX-ABC-123", billedTo);
    }

    @Test
    void m1_live_bilingual_arabicFirst_allRows() {
        BillingReceiptEmail.Rendered m = BillingReceiptEmail.render(receipt("live", "renewal", "Jumi Store", "Visa", "1019"),
            "incl. VAT", "شاملة ضريبة القيمة المضافة");
        assertThat(m.subject()).isEqualTo("إيصال دفع / Payment receipt TRC-2026-000001 · Traced");
        String h = m.html();
        assertThat(h.indexOf("إيصال دفع")).isLessThan(h.indexOf("Payment receipt"));
        assertThat(h.indexOf("dir=\"rtl\"")).isLessThan(h.indexOf("dir=\"ltr\""));
        assertThat(h).contains("TRC-2026-000001").contains("Jumi Store").contains("EGP 999.00").contains("999.00 ج.م")
            .contains("incl. VAT").contains("شاملة ضريبة القيمة المضافة").contains("Visa •••• 1019")
            .contains("TX-ABC-123").contains("Traced Plus plan · monthly · renewal").contains("باقة Traced Plus · شهري · تجديد")
            .contains("2 December 2026").contains("2 December 2026 – 1 January 2027")
            .doesNotContain("[TEST]").doesNotContain("tax invoice").doesNotContain("Tax invoice");
        assertThat(h).contains("We received your payment of EGP 999.00");
    }

    @Test
    void m2_test_markedInSubjectAndBody() {
        BillingReceiptEmail.Rendered m = BillingReceiptEmail.render(receipt("test", "first", "S", "VISA", "4242"), "incl. VAT", "x");
        assertThat(m.subject()).isEqualTo("[TEST] إيصال دفع / Payment receipt TRC-TEST-2026-000001 · Traced");
        assertThat(m.html()).contains("[TEST]").contains("no money was charged").contains("first payment").contains("أول دفعة");
    }

    @Test
    void m3_vatNoteHidden_cardAndBilledToOptional_valuesEscaped() {
        BillingReceiptEmail.Rendered m = BillingReceiptEmail.render(receipt("live", "renewal", "<script>x</script>", null, null), "", "");
        assertThat(m.html()).doesNotContain("incl. VAT").doesNotContain("•••• ").doesNotContain("<script>x")
            .contains("&lt;script&gt;x&lt;/script&gt;");
        BillingReceiptEmail.Rendered noBrand = BillingReceiptEmail.render(receipt("live", "renewal", null, null, "1019"), "", "");
        assertThat(noBrand.html()).contains("Card •••• 1019").contains("بطاقة •••• 1019").doesNotContain("Billed to");
    }

    @Test
    void m4_settings_emptyEnglishNoteHidesBoth_arabicAloneHidesArabic() {
        BillingReceiptSettings off = new BillingReceiptSettings("", "شاملة", 5, 600, 900, 120, 120);
        assertThat(off.vatNoteEn()).isEmpty();
        assertThat(off.vatNoteAr()).isEmpty();
        BillingReceiptSettings arOff = new BillingReceiptSettings("incl. VAT", "", 5, 600, 900, 120, 120);
        assertThat(arOff.vatNoteEn()).isEqualTo("incl. VAT");
        assertThat(arOff.vatNoteAr()).isEmpty();
    }

    @Test
    void m5_numberFormat_andPeriodLastDay() {
        assertThat(BillingReceipts.number("live", 2026, 1)).isEqualTo("TRC-2026-000001");
        assertThat(BillingReceipts.number("test", 2027, 123456)).isEqualTo("TRC-TEST-2027-123456");
        assertThat(BillingReceipts.number("live", 2027, 1234567)).isEqualTo("TRC-2027-1234567");
        assertThat(ReceiptFormat.periodLastDay(OffsetDateTime.parse("2026-12-01T23:43:00Z"),
            OffsetDateTime.parse("2027-01-01T23:43:00Z"))).hasToString("2027-01-01");
        // A late-night payment counts in the Cairo year: 31 Dec 23:30 UTC = 1 Jan Cairo.
        assertThat(ReceiptFormat.cairoDate(OffsetDateTime.parse("2026-12-31T23:30:00Z")).getYear()).isEqualTo(2027);
    }

    @Test
    void c1_receiptPackage_neverReachesCardSecrets() throws IOException {
        Path dir = Path.of("src/main/java/com/traceability/billing/receipt");
        List<Path> files;
        try (Stream<Path> s = Files.list(dir)) {
            files = s.filter(p -> p.toString().endsWith(".java")).toList();
        }
        assertThat(files).isNotEmpty();
        for (Path p : files) {
            String src = Files.readString(p);
            assertThat(src).as(p.toString())
                .doesNotContain("card_token").doesNotContain("agreement_id").doesNotContain("cardToken")
                .doesNotContain("agreementId").doesNotContain("BillingCardCipher").doesNotContain("CardCredentials");
        }
    }
}
