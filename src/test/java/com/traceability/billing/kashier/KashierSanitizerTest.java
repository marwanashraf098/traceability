package com.traceability.billing.kashier;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** The sanitizer on the REAL (scrubbed) response / webhook shapes recorded in the 2026-11-30 spike. */
class KashierSanitizerTest {

    private static final ObjectMapper M = new ObjectMapper();

    @Test
    void s0_fixturesCarryTheSecretsWeExpect() {
        Set<String> secrets = KashierFixtures.secrets();
        assertThat(secrets).contains("FAKE-PAYMENT-API-KEY-IN-RESPONSE", "fake-card-token-1", "fake-ccv-token-1",
                "fake-agreement-1", "owner@example.com", "01000000000", "Test Holder", "192.0.2.1", "400000");
    }

    @Test
    void s1_noSecretSurvives_inAnyRecordedResponseOrWebhook() throws Exception {
        Set<String> secrets = KashierFixtures.secrets();
        for (String f : KashierFixtures.ALL) {
            String body = KashierFixtures.body(f);
            assertClean(f, M.writeValueAsString(KashierSanitizer.sanitize(M.readTree(body))), secrets);
            assertClean(f, KashierSanitizer.sanitizedText(body.getBytes(StandardCharsets.UTF_8)), secrets);
        }
        for (String w : KashierFixtures.WEBHOOKS) {
            String raw = KashierFixtures.load(w).path("raw").asText();
            assertClean(w, KashierSanitizer.sanitizedText(raw.getBytes(StandardCharsets.UTF_8)), secrets);
        }
    }

    private static void assertClean(String fixture, String out, Set<String> secrets) {
        for (String s : secrets) assertThat(out).as("%s leaks %s", fixture, s).doesNotContain(s);
    }

    @Test
    void s2_sessionCreate_apiKeyGone_idAndUrlKept() throws Exception {
        JsonNode raw = M.readTree(KashierFixtures.body("session-create-200"));
        assertThat(raw.path("apiKey").asText()).isEqualTo("FAKE-PAYMENT-API-KEY-IN-RESPONSE");   // really there
        JsonNode s = KashierSanitizer.sanitize(raw);
        assertThat(s.has("apiKey")).isFalse();
        assertThat(s.path("_id").asText()).isEqualTo(raw.path("_id").asText());
        assertThat(s.path("sessionUrl").asText()).isEqualTo(raw.path("sessionUrl").asText());
        assertThat(M.writeValueAsString(raw)).contains("FAKE-PAYMENT-API-KEY-IN-RESPONSE");   // input untouched
    }

    @Test
    void s3_orderSearch_merchantDetailsApiKeyGone_cardMaskedToLast4() throws Exception {
        JsonNode raw = M.readTree(KashierFixtures.body("orders-search-paid"));
        assertThat(raw.path("data").get(0).path("merchantDetails").path("apiKey").isTextual()).isTrue();
        JsonNode o = KashierSanitizer.sanitize(raw).path("data").get(0);
        assertThat(o.path("merchantDetails").has("apiKey")).isFalse();
        assertThat(o.path("merchantDetails").has("businessEmail")).isFalse();
        assertThat(o.path("merchantDetails").has("businessPhone")).isFalse();
        JsonNode card = o.path("sourceOfFunds").path("cardInfo");
        assertThat(card.has("cardDataToken")).isFalse();
        assertThat(card.has("agreement")).isFalse();
        assertThat(card.has("cardHolderName")).isFalse();
        assertThat(card.path("maskedCard").asText()).isEqualTo("****0002");
        assertThat(card.path("extendedMaskedCard").asText()).isEqualTo("****0002");
        assertThat(o.path("merchantOrderId").asText()).isEqualTo("spike-e3-contauth-1");
        assertThat(o.path("orderId").asText()).isEqualTo(raw.path("data").get(0).path("orderId").asText());
        assertThat(o.path("transactions").get(0).path("transactionResponseCode").asText()).isEqualTo("00");
    }

    @Test
    void s4_webhook_cardDataTokenAndCcvTokenGone() throws Exception {
        JsonNode raw = M.readTree(KashierFixtures.load("webhook-pay-success").path("raw").asText());
        assertThat(raw.path("data").path("sourceOfFunds").path("cardInfo").path("cardDataToken").isTextual()).isTrue();
        String out = KashierSanitizer.sanitizedText(raw.toString().getBytes(StandardCharsets.UTF_8));
        assertThat(out).doesNotContain("cardDataToken").doesNotContain("ccvToken").contains("spike-e3-contauth-1");
    }

    @Test
    void s5_nonJsonBody_neverEchoed() {
        String out = KashierSanitizer.sanitizedText("<html>apiKey=LEAK-APIKEY-ROOT</html>".getBytes());
        assertThat(out).isEqualTo("<non-JSON body, 36 bytes>");
    }
}
