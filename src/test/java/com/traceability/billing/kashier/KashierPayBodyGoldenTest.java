package com.traceability.billing.kashier;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Kashier S5.1 — GOLDEN renewal request with PRODUCTION-SHAPED references: a 57-character {@link MerchantOrderIds}
 * reference and a 31-character {@link CustomerReferences} customer reference (the shapes the 2026-12-02 prod renew-now
 * sent; k4 in KashierClientTest uses short spike references). Pins the exact bytes {@code payWithToken} puts on the wire,
 * the path, the headers and the Kashier-Hash (recomputed here independently of {@link KashierSignatures}). The same
 * body + hash was accepted by Kashier TEST on 2026-12-02 (200 CAPTURED, a fresh card saved through the S4 session path).
 * A change to any of it must be re-checked against Kashier before this golden is updated.
 */
class KashierPayBodyGoldenTest {

    static final String MID = "MID-GOLDEN-1";
    static final String PAY_KEY = "golden-payment-api-key";
    static final UUID TENANT = UUID.fromString("0d6f4e9a-3b1c-4a57-9e21-5c8f7a2b1d33");
    static final UUID ATTEMPT = UUID.fromString("7a1e2c44-9f0b-4d6e-8c13-2b5a9e7f6d01");
    static final KashierClient.CardCredentials CARD =
            new KashierClient.CardCredentials("golden-card-token", "golden-agreement-id");

    /** Cross-checked with Python base64.b32encode(uuid.bytes).lower() (no padding). */
    static final String REF = "trc-bvxu5gr3drffphrblshxuky5gm-pipcyre7bngw5datfnnj473nae";
    static final String CUSTOMER = "trcc-bvxu5gr3drffphrblshxuky5gm";
    static final String WEBHOOK = "https://api.traced.example/api/v1/billing/kashier/webhook";

    static final String BODY = "{\"apiOperation\":\"PAY\",\"merchantId\":\"MID-GOLDEN-1\","
            + "\"order\":{\"reference\":\"" + REF + "\",\"amount\":\"999.00\",\"currency\":\"EGP\"},"
            + "\"paymentMethod\":{\"type\":\"CARD\",\"card\":{\"cardToken\":\"golden-card-token\","
            + "\"agreement\":{\"id\":\"golden-agreement-id\"},\"enable3DS\":false}},"
            + "\"customer\":{\"reference\":\"" + CUSTOMER + "\"},\"interactionSource\":\"CONTAUTH\","
            + "\"reconciliation\":{\"webhookUrl\":\"" + WEBHOOK + "\",\"redirect\":false},"
            + "\"serverWebhook\":\"" + WEBHOOK + "\"}";
    static final String SIGNED = "/?payment=MID-GOLDEN-1." + REF + ".999.00.EGP." + CUSTOMER;

    HttpServer server;
    final AtomicReference<String> path = new AtomicReference<>();
    final AtomicReference<String> sentBody = new AtomicReference<>();
    final AtomicReference<String> hash = new AtomicReference<>();
    final AtomicReference<String> auth = new AtomicReference<>();
    KashierClient client;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            path.set(ex.getRequestMethod() + " " + ex.getRequestURI().getRawPath());
            sentBody.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            hash.set(ex.getRequestHeaders().getFirst("Kashier-Hash"));
            auth.set(ex.getRequestHeaders().getFirst("Authorization"));
            byte[] out = KashierFixtures.body("pay-contauth-success-200").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, out.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(out); }
            ex.close();
        });
        server.start();
        URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        KashierConfig config = new KashierConfig(KashierMode.TEST, MID, PAY_KEY, "ksk_test_golden", 3_000_000,
                URI.create(WEBHOOK), URI.create("https://app.traced.example/billing/return"), Duration.ofSeconds(2),
                Duration.ofSeconds(5));
        client = new KashierClient(config, base, base);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void g1_prodShapedReferences_57and31() {
        assertThat(MerchantOrderIds.generate(TENANT, ATTEMPT)).isEqualTo(REF).hasSize(57);
        assertThat(CustomerReferences.forTenant(TENANT)).isEqualTo(CUSTOMER).hasSize(31);
        assertThat(MerchantOrderIds.parse(REF)).contains(new MerchantOrderIds.Ref(TENANT, ATTEMPT));
    }

    @Test
    void g2_payWithToken_exactWireBody_path_headers_hash() throws Exception {
        KashierClient.PaymentResult r = client.payWithToken(REF, KashierAmount.ofMinor(99_900), CARD, CUSTOMER);
        assertThat(r.outcome()).isEqualTo(KashierClient.Outcome.SUCCEEDED);
        assertThat(path.get()).isEqualTo("POST /v3/orders/");
        assertThat(sentBody.get()).isEqualTo(BODY);
        assertThat(auth.get()).as("renewals carry Kashier-Hash only").isNull();
        assertThat(hash.get()).isEqualTo(hmacHex(PAY_KEY, SIGNED));
        assertThat(hash.get()).isEqualTo(KashierSignatures.orderHashWithCustomer(PAY_KEY, MID, REF,
                KashierAmount.ofMinor(99_900), "EGP", CUSTOMER));
        assertThat(KashierSignatures.orderPath(MID, REF, "999.00", "EGP", CUSTOMER)).isEqualTo(SIGNED);
    }

    @Test
    void g3_payBody_equalsTheWireBody() {
        assertThat(client.payBody(REF, KashierAmount.ofMinor(99_900), CARD, CUSTOMER).toString()).isEqualTo(BODY);
    }

    /** Independent HMAC-SHA256 (hex, lowercase) — not KashierSignatures. */
    static String hmacHex(String key, String data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
    }
}
