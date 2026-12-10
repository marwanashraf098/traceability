package com.traceability.billing.kashier;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase A no-save-card fallback, A1 (2026-12-10): {@code traced.billing.kashier.save-card-enabled}
 * (KASHIER_SAVE_CARD_ENABLED, default true). Off → the hosted session is a plain one-time payment: no saveCard,
 * retrieveSavedCard, interactionSource or agreement — every other field exactly as with the switch on.
 *
 * Revert check: the early return in {@code KashierClient.sessionBody} removed → n2 red (saveCard / agreement sent).
 */
class KashierNoSaveCardSessionTest {

    static final Set<String> SAVE_CARD_KEYS = Set.of("saveCard", "retrieveSavedCard", "interactionSource", "agreement");

    static KashierConfig config(boolean saveCard) {
        return new KashierConfig(KashierMode.TEST, "MID-1-2", "PAYKEY", "ksk_test_SECRET", 3_000_000,
                URI.create("https://api.traced.example/api/v1/billing/kashier/webhook"),
                URI.create("https://app.traced.example/billing/return"), Duration.ofSeconds(2), Duration.ofSeconds(2),
                saveCard);
    }

    static ObjectNode body(boolean saveCard) {
        KashierClient c = new KashierClient(config(saveCard), URI.create("http://127.0.0.1:1"), URI.create("http://127.0.0.1:1"));
        return c.sessionBody(new KashierClient.SessionRequest(KashierAmount.ofMinor(99_900), "tr-abc-1", "cust-77",
                "owner@example.com", Instant.now().plusSeconds(1800), "Traced Pro — monthly"));
    }

    static Set<String> keys(JsonNode n) {
        Set<String> out = new TreeSet<>();
        n.fieldNames().forEachRemaining(out::add);
        return out;
    }

    @Test
    void n1_on_unchanged_savesTheCardWithAnAgreement() {
        ObjectNode b = body(true);
        assertThat(keys(b)).containsAll(SAVE_CARD_KEYS);
        assertThat(b.path("saveCard").asText()).isEqualTo("forced");
        assertThat(b.path("retrieveSavedCard").asBoolean(true)).isFalse();
        assertThat(b.path("interactionSource").asText()).isEqualTo("RECURRING");
        assertThat(b.path("agreement").path("type").asText()).isEqualTo("RECURRING");
    }

    @Test
    void n2_off_plainPayment_noSaveCardFields_everythingElseIdentical() {
        ObjectNode on = body(true);
        ObjectNode off = body(false);
        for (String k : SAVE_CARD_KEYS) assertThat(off.has(k)).as(k).isFalse();
        Set<String> expected = new TreeSet<>(keys(on));
        expected.removeAll(SAVE_CARD_KEYS);
        assertThat(keys(off)).isEqualTo(expected);
        for (String k : expected) {
            if (k.equals("expireAt")) continue;   // each body takes its own "now + 30 min"
            assertThat(off.get(k)).as(k).isEqualTo(on.get(k));
        }
        assertThat(off.path("amount").asText()).isEqualTo("999.00");
        assertThat(off.path("merchantOrderId").asText()).isEqualTo("tr-abc-1");
        assertThat(off.path("customer").path("reference").asText()).isEqualTo("cust-77");
        assertThat(off.path("enable3DS").asBoolean()).isTrue();
    }

    @Test
    void n3_config_defaultTrue_onlyTheWordFalseTurnsItOff() {
        assertThat(config(true).saveCardEnabled()).isTrue();
        assertThat(new KashierConfig(KashierMode.TEST, "M", "P", "ksk_test_x", 1, null, null, Duration.ofSeconds(1),
                Duration.ofSeconds(1)).saveCardEnabled()).as("the 9-argument constructor").isTrue();
        assertThat(readSwitch(null)).isTrue();
        assertThat(readSwitch("true")).isTrue();
        assertThat(readSwitch("false")).isFalse();
        assertThat(readSwitch(" FALSE ")).isFalse();
    }

    @Test
    void n4_yamlDefault_isTrue() throws Exception {
        String yml = Files.readString(Path.of("src/main/resources/application.yml"));
        assertThat(yml).contains("save-card-enabled: ${KASHIER_SAVE_CARD_ENABLED:true}");
    }

    private static boolean readSwitch(String value) {
        MockEnvironment env = new MockEnvironment()
                .withProperty("traced.billing.kashier.mode", "test")
                .withProperty("traced.billing.kashier.test.merchant-id", "MID-1")
                .withProperty("traced.billing.kashier.test.payment-api-key", "pay-key-fixture")
                .withProperty("traced.billing.kashier.test.secret-key", "ksk_test_fixture")
                .withProperty("traced.billing.kashier.server-webhook-url", "https://app.example.test/api/v1/billing/kashier/webhook")
                .withProperty("traced.billing.kashier.merchant-redirect-url", "https://app.example.test/billing/return");
        if (value != null) env.setProperty(KashierConfig.SAVE_CARD_ENABLED, value);
        return KashierConfig.from(env).saveCardEnabled();
    }
}
