package com.traceability.billing.kashier;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 2026-12-05 — a prod "Use another card" createSession got HTTP 403 and Kashier's reason was lost (the body was only
 * logged at DEBUG). A refused call now logs ONE WARN with Kashier's own words, allow-listed and scrubbed: never the
 * body, an api key, a card token, an agreement id or a ksk_ value.
 *
 * Revert check: remove the WARN in KashierClient.requireOk → w1 red.
 */
class KashierRefusalReasonTest {

    static final String PAY_KEY = "PAYKEY-SECRET-VALUE-0001";
    static final String SECRET = "ksk_test_SECRET-VALUE-0002";
    static final String LEAK_TOKEN = "cdt7f3a9b2c4d5e6f708192a3b4c5d6e7f";
    static final String LEAK_AGREEMENT = "agr-LEAK-AGREEMENT-VALUE";

    private final ObjectMapper m = new ObjectMapper();
    private HttpServer server;
    private final AtomicInteger status = new AtomicInteger(403);
    private final AtomicReference<String> body = new AtomicReference<>("{}");
    private final AtomicReference<String> contentType = new AtomicReference<>("application/json");
    private KashierClient client;
    private ListAppender<ILoggingEvent> logs;
    private Logger logger;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/", ex -> {
            ex.getRequestBody().readAllBytes();
            byte[] out = body.get().getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", contentType.get());
            ex.sendResponseHeaders(status.get(), out.length == 0 ? -1 : out.length);
            if (out.length > 0) try (OutputStream os = ex.getResponseBody()) { os.write(out); }
            ex.close();
        });
        server.start();
        URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        client = new KashierClient(new KashierConfig(KashierMode.TEST, "MID-1-2", PAY_KEY, SECRET, 3_000_000,
                URI.create("https://api.traced.example/api/v1/billing/kashier/webhook"),
                URI.create("https://app.traced.example/billing/return"), Duration.ofSeconds(2), Duration.ofSeconds(2)),
                base, base);
        logger = (Logger) LoggerFactory.getLogger(KashierClient.class);
        logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void stop() {
        logger.detachAppender(logs);
        server.stop(0);
    }

    private KashierClient.SessionRequest session() {
        return new KashierClient.SessionRequest(KashierAmount.ofMinor(119_900), "trc-abc-1", "trcc-cust-77", null,
                Instant.now().plusSeconds(1800), "Traced Pro — monthly renewal");
    }

    private List<String> warns() {
        return logs.list.stream().filter(e -> e.getLevel() == Level.WARN).map(ILoggingEvent::getFormattedMessage)
                .toList();
    }

    /** INFO and above — what production logs (com.traceability at INFO). The pre-existing DEBUG body line is
     *  KashierSanitizer's field-level scrub only and is not emitted in production. */
    private String allLogs() {
        return String.join("\n", logs.list.stream().filter(e -> e.getLevel().isGreaterOrEqual(Level.INFO))
                .map(ILoggingEvent::getFormattedMessage).toList());
    }

    @Test
    void w1_403_withAMessage_oneWarnWithKashierWords_noSecrets() {
        status.set(403);
        body.set("""
                {"status":"FAILURE","message":"Merchant is not allowed to create sessions for this customer",
                 "apiKey":"%s","merchantDetails":{"apiKey":"%s"},"cardDataToken":"%s","ccvToken":"%s",
                 "agreementId":"%s","error":{"cause":"customer blocked %s","code":"forbidden"}}
                """.formatted(PAY_KEY, PAY_KEY, LEAK_TOKEN, LEAK_TOKEN, LEAK_AGREEMENT, SECRET));
        assertThatThrownBy(() -> client.createSession(session()))
                .isInstanceOf(KashierException.class)
                .satisfies(e -> assertThat(((KashierException) e).httpStatus()).isEqualTo(403));
        List<String> w = warns();
        assertThat(w).hasSize(1);
        assertThat(w.get(0)).contains("Kashier createSession refused status=403")
                .contains("Merchant is not allowed to create sessions for this customer")
                .contains("error.code=forbidden")
                .contains("status=FAILURE");
        assertThat(w.get(0).length()).isLessThan(300);
        String all = allLogs();
        for (String secret : List.of(PAY_KEY, SECRET, LEAK_TOKEN, LEAK_AGREEMENT, "ksk_")) {
            assertThat(all).doesNotContain(secret);
        }
    }

    @Test
    void w2_403_htmlBody_lengthOnly_neverTheText() {
        status.set(403);
        contentType.set("text/html");
        body.set("<html><body>Forbidden " + PAY_KEY + "</body></html>");
        assertThatThrownBy(() -> client.createSession(session())).isInstanceOf(KashierException.class);
        assertThat(warns()).singleElement().asString()
                .contains("status=403").contains("non-JSON body,").contains("bytes")
                .doesNotContain("Forbidden").doesNotContain(PAY_KEY);
    }

    @Test
    void w3_jsonWithoutAMessage_fieldNamesOnly() throws Exception {
        String r = KashierClient.refusalReason(new byte[] {1}, m.readTree(
                "{\"apiKey\":\"" + PAY_KEY + "\",\"foo\":1,\"bar\":{\"x\":2}}"));
        assertThat(r).startsWith("no message; fields=").contains("foo").contains("bar").doesNotContain(PAY_KEY);
    }

    @Test
    void w4_messages_array_and_longMessage_cappedAt200() throws Exception {
        String r = KashierClient.refusalReason(new byte[] {1}, m.readTree(
                "{\"messages\":[{\"message\":\"first\"},\"second\",{\"en\":\"third\"}]}"));
        assertThat(r).isEqualTo("messages=first | second | third");
        String longMsg = "word ".repeat(100);
        assertThat(KashierClient.refusalReason(new byte[] {1}, m.readTree("{\"message\":\"" + longMsg + "\"}")))
                .hasSizeLessThanOrEqualTo(200);
    }

    @Test
    void w5_emptyBody() {
        assertThat(KashierClient.refusalReason(new byte[0], null)).isEqualTo("empty body");
    }
}
