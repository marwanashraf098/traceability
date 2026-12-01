package com.traceability.billing.kashier;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Kashier S4 — what the order hash (Kashier-Hash on a renewal) is computed over, as proven against Kashier TEST on
 * 2026-12-01 with a saved card: the EXACT amount string the request body carries. Body "999.00" + hash over "999.00"
 * → 200 CAPTURED; body "999.00" + hash over "999" → 403 "invalid authorization"; body "10.50" + hash over "10.5" →
 * 403. (Kashier's own SESSION paymentParams.hash is over its normalised number "999" — a different thing; sessions
 * are authenticated with the secret key, never our hash.) So: one string, {@link KashierAmount#toMajor}, used for
 * both the body and the hash — never re-format one of them.
 */
class KashierAmountHashTest {

    static final String KEY = "test-payment-api-key-fixture";

    @Test
    void h1_toMajor_isTheStringKashierHashes() {
        assertThat(KashierAmount.ofMinor(99900).toMajor()).isEqualTo("999.00");
        assertThat(KashierAmount.ofMinor(999000).toMajor()).isEqualTo("9990.00");
        assertThat(KashierAmount.ofMinor(1050).toMajor()).isEqualTo("10.50");
        assertThat(KashierAmount.ofMinor(1005).toMajor()).isEqualTo("10.05");
    }

    @Test
    void h2_renewalHashAndBody_useTheSameAmountString() {
        KashierConfig cfg = new KashierConfig(KashierMode.TEST, "MID-1", KEY, "ksk_test_x", KashierAmount.DEFAULT_MAX_MINOR,
                URI.create("https://a.example/w"), URI.create("https://a.example/r"), Duration.ofSeconds(1), Duration.ofSeconds(1));
        KashierClient client = new KashierClient(cfg);
        KashierClient.CardCredentials card = new KashierClient.CardCredentials("tok", "agr");
        for (long minor : new long[]{99900, 999000, 1050, 1005}) {
            String ref = MerchantOrderIds.generate(UUID.randomUUID(), UUID.randomUUID());
            KashierAmount amount = KashierAmount.ofMinor(minor);
            ObjectNode body = client.payBody(ref, amount, card, "trcc-x");
            String sent = body.path("order").path("amount").asText();
            assertThat(sent).isEqualTo(amount.toMajor());
            String hash = KashierSignatures.orderHashWithCustomer(KEY, "MID-1", ref, amount, "EGP", "trcc-x");
            assertThat(hash).isEqualTo(KashierSignatures.hmacHex(KEY,
                    "/?payment=MID-1." + ref + "." + sent + ".EGP.trcc-x"));
            // never the stripped form ("999", "10.5")
            String stripped = new java.math.BigDecimal(sent).stripTrailingZeros().toPlainString();
            if (!stripped.equals(sent)) {
                assertThat(hash).isNotEqualTo(KashierSignatures.hmacHex(KEY,
                        "/?payment=MID-1." + ref + "." + stripped + ".EGP.trcc-x"));
            }
        }
    }

    @Test
    void c1_customerReference_trccPlusBase32_deterministic() {
        UUID t = UUID.fromString("9051048a-48bc-4dc9-ba56-86bb3e89bd5d");
        String r = CustomerReferences.forTenant(t);
        assertThat(r).startsWith("trcc-").hasSize(31).matches("trcc-[a-z2-7]{26}");
        assertThat(CustomerReferences.forTenant(t)).isEqualTo(r);
        assertThat(MerchantOrderIds.generate(t, UUID.randomUUID())).startsWith("trc-" + r.substring(5) + "-");
    }
}
