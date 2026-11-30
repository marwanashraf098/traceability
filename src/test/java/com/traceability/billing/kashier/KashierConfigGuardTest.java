package com.traceability.billing.kashier;

import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;

import java.net.URI;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Kashier S2 startup guard on the REAL application.yml (no OS env), plus one real SpringApplication start
 * (proves the META-INF/spring.factories registration).
 */
class KashierConfigGuardTest {

    private static final Path MAIN_YML = Path.of("src/main/resources/application.yml");
    private static final KashierConfigPostProcessor EPP = new KashierConfigPostProcessor();

    static final String TEST_SECRET = "ksk_test_SECRETVALUE123";
    static final String LIVE_SECRET = "ksk_live_SECRETVALUE456";

    private static StandardEnvironment env(Map<String, Object> overrides) throws Exception {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        List<PropertySource<?>> yml = new YamlPropertySourceLoader().load("main-yml", new FileSystemResource(MAIN_YML));
        yml.forEach(env.getPropertySources()::addLast);
        env.getPropertySources().addFirst(new MapPropertySource("overrides", overrides));
        return env;
    }

    private static Map<String, Object> m(Object... kv) {
        Map<String, Object> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    /** Billing on, test mode, local, every test key set. */
    private static Map<String, Object> goodTest(Object... kv) {
        Map<String, Object> m = m("traced.billing.enabled", "true",
                "traced.billing.kashier.mode", "test",
                "traced.billing.kashier.test.merchant-id", "MID-TEST-1",
                "traced.billing.kashier.test.payment-api-key", "PAYKEYVALUE-T",
                "traced.billing.kashier.test.secret-key", TEST_SECRET);
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    /** Billing on, live mode, production, every live key set, https URLs. */
    private static Map<String, Object> goodLive(Object... kv) {
        Map<String, Object> m = m("traced.billing.enabled", "true",
                "traced.environment", "production",
                "traced.billing.kashier.mode", "live",
                "traced.billing.kashier.live.merchant-id", "MID-LIVE-1",
                "traced.billing.kashier.live.payment-api-key", "PAYKEYVALUE-L",
                "traced.billing.kashier.live.secret-key", LIVE_SECRET,
                "shopify.webhook-base-url", "https://api.traced.example",
                "shopify.app-url", "https://app.traced.example");
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    private static void run(Map<String, Object> overrides) throws Exception {
        EPP.postProcessEnvironment(env(overrides), null);
    }

    @Test
    void g0_billingOff_noKashierCheck() {
        assertThatCode(() -> run(m())).doesNotThrowAnyException();
        assertThatCode(() -> run(m("traced.billing.kashier.mode", "live"))).doesNotThrowAnyException();
    }

    @Test
    void g1_billingOn_missingMode_refused() {
        assertThatThrownBy(() -> run(m("traced.billing.enabled", "true")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("KASHIER_MODE is not set");
        assertThatThrownBy(() -> run(goodTest("traced.billing.kashier.mode", "sandbox")))
                .hasMessageContaining("KASHIER_MODE must be 'test' or 'live'");
    }

    @Test
    void g2_tenantListAlone_turnsTheCheckOn() {
        assertThatThrownBy(() -> run(m("traced.billing.tenants", "00000000-0000-0000-0000-000000000001")))
                .hasMessageContaining("KASHIER_MODE is not set");
    }

    @Test
    void g3_goodTest_local_starts_andDefaultsResolve() throws Exception {
        assertThatCode(() -> run(goodTest())).doesNotThrowAnyException();
        KashierConfig c = KashierConfig.from(env(goodTest()));
        assertThat(c.mode()).isEqualTo(KashierMode.TEST);
        assertThat(c.maxAmountMinor()).isEqualTo(3_000_000);
        assertThat(c.serverWebhookUrl()).isEqualTo(URI.create("http://localhost:8080/api/v1/billing/kashier/webhook"));
        assertThat(c.merchantRedirectUrl()).isEqualTo(URI.create("http://localhost:5173/billing/return"));
        assertThat(c.toString()).doesNotContain(TEST_SECRET).doesNotContain("PAYKEYVALUE").doesNotContain("MID-TEST-1");
        assertThat(KashierMode.TEST.apiBase()).isEqualTo("https://test-api.kashier.io");
        assertThat(KashierMode.TEST.fepBase()).isEqualTo("https://test-fep.kashier.io");
        assertThat(KashierMode.LIVE.apiBase()).isEqualTo("https://api.kashier.io");
        assertThat(KashierMode.LIVE.fepBase()).isEqualTo("https://fep.kashier.io");
    }

    @Test
    void g4_eachMissingKey_refused_namingVariableNotValue() {
        for (String k : List.of("merchant-id", "payment-api-key", "secret-key")) {
            String var = "KASHIER_TEST_" + k.toUpperCase().replace('-', '_');
            assertThatThrownBy(() -> run(goodTest("traced.billing.kashier.test." + k, "")))
                    .hasMessageContaining(var + " is not set")
                    .satisfies(e -> assertThat(e.getMessage()).doesNotContain(TEST_SECRET).doesNotContain("PAYKEYVALUE"));
        }
    }

    @Test
    void g5_secretKeyWrongPrefix_refused() {
        assertThatThrownBy(() -> run(goodTest("traced.billing.kashier.test.secret-key", LIVE_SECRET)))
                .hasMessageContaining("KASHIER_TEST_SECRET_KEY does not start with ksk_test_")
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain(LIVE_SECRET));
        assertThatThrownBy(() -> run(goodLive("traced.billing.kashier.live.secret-key", TEST_SECRET)))
                .hasMessageContaining("KASHIER_LIVE_SECRET_KEY does not start with ksk_live_")
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain(TEST_SECRET));
    }

    @Test
    void g6_liveOutsideProduction_refused() {
        assertThatThrownBy(() -> run(goodLive("traced.environment", "local")))
                .hasMessageContaining("KASHIER_MODE=live is only allowed with TRACED_ENVIRONMENT=production");
        assertThatCode(() -> run(goodLive())).doesNotThrowAnyException();
    }

    @Test
    void g7_testInProduction_refusedUnlessAllowFlag() {
        Object[] prod = {"traced.environment", "production",
                "shopify.webhook-base-url", "https://api.traced.example", "shopify.app-url", "https://app.traced.example"};
        assertThatThrownBy(() -> run(goodTest(prod)))
                .hasMessageContaining("KASHIER_MODE=test in production needs KASHIER_ALLOW_TEST_IN_PRODUCTION=true");
        Map<String, Object> allowed = goodTest(prod);
        allowed.put("traced.billing.kashier.allow-test-in-production", "true");
        assertThatCode(() -> run(allowed)).doesNotThrowAnyException();
    }

    @Test
    void g8_onlyTheCurrentModesKeysAreRead() throws Exception {
        // live mode with NO test keys and garbage in the test slot: fine; test values never used
        KashierConfig c = KashierConfig.from(env(goodLive("traced.billing.kashier.test.secret-key", "garbage")));
        assertThat(c.secretKey()).isEqualTo(LIVE_SECRET);
        assertThat(c.merchantId()).isEqualTo("MID-LIVE-1");
        // test mode with live keys only: refused (the live ones are not read)
        assertThatThrownBy(() -> run(m("traced.billing.enabled", "true", "traced.billing.kashier.mode", "test",
                "traced.billing.kashier.live.merchant-id", "MID-LIVE-1",
                "traced.billing.kashier.live.payment-api-key", "PAYKEYVALUE-L",
                "traced.billing.kashier.live.secret-key", LIVE_SECRET)))
                .hasMessageContaining("KASHIER_TEST_MERCHANT_ID is not set");
    }

    @Test
    void g9_urlsAndCap() {
        assertThatThrownBy(() -> run(goodLive("shopify.app-url", "http://app.traced.example")))
                .hasMessageContaining("KASHIER_MERCHANT_REDIRECT_URL must be https in production");
        assertThatThrownBy(() -> run(goodTest("traced.billing.kashier.server-webhook-url", "/relative")))
                .hasMessageContaining("KASHIER_SERVER_WEBHOOK_URL is not an absolute http(s) URL");
        assertThatThrownBy(() -> run(goodTest("traced.billing.kashier.max-amount-egp", "0")))
                .hasMessageContaining("KASHIER_MAX_AMOUNT_EGP must be between");
        assertThatThrownBy(() -> run(goodTest("traced.billing.kashier.read-timeout", "forever")))
                .hasMessageContaining("KASHIER_READ_TIMEOUT is not a duration");
    }

    @Configuration
    static class Empty {}

    @Test
    void st1_realStart_liveInLocal_refuses_viaSpringFactories() {
        assertThatThrownBy(() -> {
            try (ConfigurableApplicationContext ignored = new SpringApplicationBuilder(Empty.class)
                    .web(WebApplicationType.NONE).registerShutdownHook(false)
                    .run("--traced.billing.enabled=true", "--traced.billing.kashier.mode=live",
                            "--traced.billing.kashier.live.merchant-id=MID-LIVE-1",
                            "--traced.billing.kashier.live.payment-api-key=PAYKEYVALUE-L",
                            "--traced.billing.kashier.live.secret-key=" + LIVE_SECRET)) {
                // not reached
            }
        }).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Kashier billing is on — refusing to start")
                .hasMessageContaining("KASHIER_MODE=live is only allowed with TRACED_ENVIRONMENT=production")
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain(LIVE_SECRET));
    }
}
