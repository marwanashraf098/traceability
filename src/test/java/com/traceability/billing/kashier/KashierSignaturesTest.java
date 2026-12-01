package com.traceability.billing.kashier;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Kashier S2 crypto. Kashier's own documented examples (developers.kashier.io, docs/direct-api/hashing and
 * docs/webhooks, key "11111") plus fixtures computed independently (Python hmac) with a test key.
 */
class KashierSignaturesTest {

    private static final ObjectMapper M = new ObjectMapper();
    private static final String KEY = "test-payment-api-key";
    private static final String MID = "MID-1-2";

    // ── order / token hash ───────────────────────────────────────────────────

    @Test
    void h1_documentedOrderHashExample() {
        // "The result hash for /?payment=mid-0-1.99.20.EGP with key 11111 should be 606a8a…"
        String path = KashierSignatures.orderPath("mid-0-1", "99", "20", "EGP", null);
        assertThat(path).isEqualTo("/?payment=mid-0-1.99.20.EGP");
        assertThat(KashierSignatures.hmacHex("11111", path))
                .isEqualTo("606a8a1307d64caf4e2e9bb724738f115a8972c27eccb2a8acd9194c357e4bec");
    }

    @Test
    void h2_orderHash_withoutCustomer_fixture() {
        assertThat(KashierSignatures.orderHash(KEY, MID, "tr-abc-1", KashierAmount.ofMinor(99_900), "EGP"))
                .isEqualTo("a50fab68d4190e6c159f18f305be9298125e0460805ade72f47ddafbb45ca0b5");
    }

    @Test
    void h3_orderHash_withCustomerSuffix_fixture() {
        assertThat(KashierSignatures.orderHashWithCustomer(KEY, MID, "tr-abc-1", KashierAmount.ofMinor(99_900),
                "EGP", "cust-77"))
                .isEqualTo("2c70ae55d3c8a71ca6f37ce0acf33239bc6a5877c68d7f6241372b9441d003cd");
        assertThatThrownBy(() -> KashierSignatures.orderHashWithCustomer(KEY, MID, "r", KashierAmount.ofMinor(100),
                "EGP", " ")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void h4_tokenHash_fixture() {
        assertThat(KashierSignatures.tokenHash(KEY, MID, "cust-77"))
                .isEqualTo("0c1543a1460828faff4170fa5fef906f6a383815369d5282770292cf3d7317de");
    }

    // ── webhook ──────────────────────────────────────────────────────────────

    private static final String DOC_WEBHOOK = """
            {"event":"pay","data":{"amount":1,"channel":"online | e-commerce","currency":"EGP",
             "kashierOrderId":"9ad06b17-755b-4e21-9774-aff3e2726ac9","merchantOrderId":"1653481557813",
             "method":"card","orderReference":"TEST-ORD-38855","status":"SUCCESS","transactionId":"TX-249893963",
             "transactionResponseCode":"00",
             "signatureKeys":["transactionResponseCode","transactionId","status","orderReference","method",
               "merchantOrderId","kashierOrderId","currency","channel","amount"]}}""";
    private static final String DOC_SIG = "9610477b2255b2a8ef84fd89adfaa5f1305ff9c20324205851890f1ea03109f4";

    @Test
    void w1_documentedWebhookExample_verifies() {
        assertThat(KashierSignatures.rfc3986("online | e-commerce")).isEqualTo("online%20%7C%20e-commerce");
        KashierSignatures.WebhookVerification v = KashierSignatures.verifyWebhook("11111", DOC_WEBHOOK, DOC_SIG);
        assertThat(v.valid()).isTrue();
        assertThat(v.signed("channel")).isEqualTo("online | e-commerce");
        assertThat(v.signed("amount")).isEqualTo("1");
        // header case / surrounding space doesn't matter (hex)
        assertThat(KashierSignatures.verifyWebhook("11111", DOC_WEBHOOK, " " + DOC_SIG.toUpperCase() + " ").valid())
                .isTrue();
    }

    private static final String FIXTURE_WEBHOOK = """
            {"event":"pay","data":{"amount":999.50,"currency":"EGP","merchantOrderId":"tr-abc-1","status":"SUCCESS",
             "transactionId":"TX-1","cardDataToken":"tok-SECRET-1","ccvToken":"ccv-SECRET-2",
             "signatureKeys":["status","amount","currency","merchantOrderId","transactionId"]}}""";
    private static final String FIXTURE_SIG = "ab8d13c2a88c9363b2cb66f83938cf4219568b1c9f9348e976327f6db639c191";

    @Test
    void w2_fixture_verifies_numberAsJsString_andUnsignedKeysCantBeRead() {
        KashierSignatures.WebhookVerification v = KashierSignatures.verifyWebhook(KEY, FIXTURE_WEBHOOK, FIXTURE_SIG);
        assertThat(v.valid()).isTrue();
        assertThat(v.signed("amount")).isEqualTo("999.5");
        assertThat(v.signedKeys()).containsExactly("amount", "currency", "merchantOrderId", "status", "transactionId");
        assertThatThrownBy(() -> v.signed("cardDataToken")).isInstanceOf(IllegalArgumentException.class);
        assertThat(v.toString()).doesNotContain("SECRET").doesNotContain("SUCCESS");
    }

    @Test
    void w3_tamperedValue_isInvalid() {
        String tampered = FIXTURE_WEBHOOK.replace("\"status\":\"SUCCESS\"", "\"status\":\"FAILURE\"");
        assertThat(KashierSignatures.verifyWebhook(KEY, tampered, FIXTURE_SIG).valid()).isFalse();
        String amount = FIXTURE_WEBHOOK.replace("999.50", "1999.50");
        assertThat(KashierSignatures.verifyWebhook(KEY, amount, FIXTURE_SIG).valid()).isFalse();
        assertThat(KashierSignatures.verifyWebhook("other-key", FIXTURE_WEBHOOK, FIXTURE_SIG).valid()).isFalse();
        KashierSignatures.WebhookVerification bad = KashierSignatures.verifyWebhook(KEY, tampered, FIXTURE_SIG);
        assertThatThrownBy(() -> bad.signed("status")).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void w4_missingOrEmptyKeysOrHeader_isInvalid() {
        assertThat(KashierSignatures.verifyWebhook(KEY, FIXTURE_WEBHOOK, null).valid()).isFalse();
        assertThat(KashierSignatures.verifyWebhook(KEY, FIXTURE_WEBHOOK, "").valid()).isFalse();
        String noKeys = FIXTURE_WEBHOOK.replaceAll(",\\s*\"signatureKeys\":\\[[^]]*]", "");
        assertThat(noKeys).doesNotContain("signatureKeys");
        assertThat(KashierSignatures.verifyWebhook(KEY, noKeys, FIXTURE_SIG).valid()).isFalse();
        String empty = FIXTURE_WEBHOOK.replaceAll("\"signatureKeys\":\\[[^]]*]", "\"signatureKeys\":[]");
        assertThat(KashierSignatures.verifyWebhook(KEY, empty, FIXTURE_SIG).valid()).isFalse();
        // HMAC of the empty string must not be accepted either
        assertThat(KashierSignatures.verifyWebhook(KEY, empty, KashierSignatures.hmacHex(KEY, "")).valid()).isFalse();
        assertThat(KashierSignatures.verifyWebhook(KEY, "not json", FIXTURE_SIG).valid()).isFalse();
        assertThat(KashierSignatures.verifyWebhook(KEY, "{}", FIXTURE_SIG).valid()).isFalse();
    }

    @Test
    void w5_objectValueInSignatureKeys_isInvalid() {
        String withObject = FIXTURE_WEBHOOK.replace("\"status\":\"SUCCESS\"", "\"status\":{\"a\":1}");
        assertThat(KashierSignatures.verifyWebhook(KEY, withObject, FIXTURE_SIG).valid()).isFalse();
    }

    @Test
    void w6_sessionExpiredStyleEvent_withUnverifiableSignature_isJustInvalid() {
        String expired = """
                {"event":"session_expired","data":{"sessionId":"s1","status":"EXPIRED",
                 "signatureKeys":["sessionId","status"]}}""";
        assertThat(KashierSignatures.verifyWebhook(KEY, expired, "deadbeef").valid()).isFalse();
    }

    // ── the spike's recorded webhooks (scrubbed; signatures recomputed in Python with KashierFixtures.KEY) ──

    @Test
    void w7_recordedWebhooks_paySuccessFailureRefund_verify_onlySignedValuesReadable() throws Exception {
        for (String w : List.of("webhook-pay-success", "webhook-pay-failure", "webhook-refund-success")) {
            JsonNode f = KashierFixtures.load(w);
            String raw = f.path("raw").asText();
            KashierSignatures.WebhookVerification v =
                    KashierSignatures.verifyWebhook(KashierFixtures.KEY, raw, f.path("signature").asText());
            assertThat(v.valid()).as(w).isTrue();
            assertThat(v.signedKeys()).containsExactly("amount", "channel", "currency", "kashierOrderId",
                    "merchantOrderId", "method", "orderReference", "status", "transactionId", "transactionResponseCode");
            JsonNode data = M.readTree(raw).path("data");
            assertThat(v.signed("kashierOrderId")).isEqualTo(data.path("kashierOrderId").asText());
            assertThat(v.signed("channel")).isEqualTo("online | e-commerce");
            assertThat(v.signed("status")).isEqualTo(data.path("status").asText());
            // the token / agreement are in the body but NOT signed — they can't be read through the verifier
            assertThat(data.path("sourceOfFunds").path("cardInfo").path("cardDataToken").isTextual()).isTrue();
            assertThatThrownBy(() -> v.signed("sourceOfFunds")).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> v.signed("cardDataToken")).isInstanceOf(IllegalArgumentException.class);
            // tampering with a signed value (status, amount) or using another key → INVALID
            String tampered = raw.replace("\"status\":\"" + data.path("status").asText() + "\"",
                    "\"status\":\"" + ("SUCCESS".equals(data.path("status").asText()) ? "FAILURE" : "SUCCESS") + "\"");
            assertThat(tampered).isNotEqualTo(raw);
            assertThat(KashierSignatures.verifyWebhook(KashierFixtures.KEY, tampered, f.path("signature").asText())
                    .valid()).as(w + " tampered").isFalse();
            String amount = raw.replace("\"amount\":" + data.path("amount").asText() + ",", "\"amount\":999999,");
            assertThat(amount).isNotEqualTo(raw);
            assertThat(KashierSignatures.verifyWebhook(KashierFixtures.KEY, amount, f.path("signature").asText())
                    .valid()).isFalse();
            assertThat(KashierSignatures.verifyWebhook("other-key", raw, f.path("signature").asText()).valid())
                    .isFalse();
        }
        // failure webhook: the decline code is signed
        JsonNode fail = KashierFixtures.load("webhook-pay-failure");
        assertThat(KashierSignatures.verifyWebhook(KashierFixtures.KEY, fail.path("raw").asText(),
                fail.path("signature").asText()).signed("transactionResponseCode")).isEqualTo("68");
    }

    @Test
    void w8_recordedSessionExpired_withoutAVerifiableSignature_isInvalid() {
        JsonNode f = KashierFixtures.load("webhook-session-expired");
        assertThat(f.path("signature").isNull()).isTrue();
        String raw = f.path("raw").asText();
        assertThat(raw).contains("\"event\":\"session_expired\"");
        assertThat(KashierSignatures.verifyWebhook(KashierFixtures.KEY, raw, null).valid()).isFalse();
        assertThat(KashierSignatures.verifyWebhook(KashierFixtures.KEY, raw, "0".repeat(64)).valid()).isFalse();
    }

    @Test
    void r3_recordedRedirect_verifies_tamperedOrTokenDropped_doesNot() {
        JsonNode p = KashierFixtures.load("redirect-query").path("params");
        Map<String, String> q = new HashMap<>();
        p.fields().forEachRemaining(e -> q.put(e.getKey(), e.getValue().asText()));
        assertThat(q).containsKeys("cardDataToken", "mode");
        assertThat(KashierSignatures.verifyRedirect(KashierFixtures.KEY, q)).isTrue();
        Map<String, String> t = new HashMap<>(q);
        t.put("paymentStatus", "FAILURE");
        assertThat(KashierSignatures.verifyRedirect(KashierFixtures.KEY, t)).isFalse();
        Map<String, String> noToken = new HashMap<>(q);
        noToken.remove("cardDataToken");   // now signed as "null" → no longer matches
        assertThat(KashierSignatures.verifyRedirect(KashierFixtures.KEY, noToken)).isFalse();
        Map<String, String> mode = new HashMap<>(q);
        mode.put("mode", "live");          // mode is not signed
        assertThat(KashierSignatures.verifyRedirect(KashierFixtures.KEY, mode)).isTrue();
    }

    // ── redirect ─────────────────────────────────────────────────────────────

    private static Map<String, String> redirect() {
        Map<String, String> q = new HashMap<>();
        q.put("paymentStatus", "SUCCESS");
        // cardDataToken absent → signed as the literal "null"
        q.put("maskedCard", "512345******1234");
        q.put("merchantOrderId", "tr-abc-1");
        q.put("orderId", "ord-9");
        q.put("cardBrand", "Mastercard");
        q.put("orderReference", "TEST-ORD-1");
        q.put("transactionId", "TX-1");
        q.put("amount", "999.00");
        q.put("currency", "EGP");
        q.put("mode", "test");   // not signed
        q.put("signature", "e256b6cbdce799c4661822d122380cd1417718eae17f0212ec8eb08d37ea92e6");
        return q;
    }

    @Test
    void r1_redirect_fixture_verifies_absentIsNull_andExtraParamsIgnored() {
        assertThat(KashierSignatures.redirectPayload(redirect())).startsWith(
                "paymentStatus=SUCCESS&cardDataToken=null&maskedCard=512345******1234&merchantOrderId=tr-abc-1");
        assertThat(KashierSignatures.verifyRedirect(KEY, redirect())).isTrue();
    }

    @Test
    void r2_redirect_tampered_orMissingSignature_isInvalid() {
        Map<String, String> q = redirect();
        q.put("paymentStatus", "FAILURE");
        assertThat(KashierSignatures.verifyRedirect(KEY, q)).isFalse();
        Map<String, String> a = redirect();
        a.put("amount", "1.00");
        assertThat(KashierSignatures.verifyRedirect(KEY, a)).isFalse();
        Map<String, String> s = redirect();
        s.remove("signature");
        assertThat(KashierSignatures.verifyRedirect(KEY, s)).isFalse();
        Map<String, String> t = redirect();
        t.put("cardDataToken", "tok");   // present ≠ "null"
        assertThat(KashierSignatures.verifyRedirect(KEY, t)).isFalse();
    }

    // ── constant time ────────────────────────────────────────────────────────

    /** Every signature comparison is MessageDigest.isEqual — no String.equals / compareTo / contentEquals. */
    @Test
    void c1_sourceScan_constantTimeCompareOnly() throws Exception {
        String src = Files.readString(Path.of("src/main/java/com/traceability/billing/kashier/KashierSignatures.java"));
        String code = src.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("//[^\\n]*", "");
        assertThat(code).contains("MessageDigest.isEqual(");
        assertThat(Pattern.compile("\\.(equals|equalsIgnoreCase|contentEquals|compareTo|compareToIgnoreCase)\\(")
                .matcher(code).find()).as("non-constant-time comparison in KashierSignatures").isFalse();
        assertThat(code).doesNotContain("Arrays.equals(").doesNotContain("Objects.equals(");
    }
}
