package com.traceability.billing.kashier;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/**
 * MANUAL contract check against Kashier TEST — NOT part of the test suite (no @Test, the name doesn't end in Test, so
 * Surefire never runs it). Calls createSession, then getOrderByReference for the same reference, and prints ONLY
 * outcomes / statuses — never a key, the session URL, a token or a body. Refuses anything but TEST mode keys.
 *
 * <pre>
 * mvn -q -o test-compile -Dskip.npm -Dskip.installnodenpm
 * mvn -q -o dependency:build-classpath -Dmdep.outputFile=target/cp.txt
 * KASHIER_TEST_MERCHANT_ID=… KASHIER_TEST_PAYMENT_API_KEY=… KASHIER_TEST_SECRET_KEY=ksk_test_… \
 *   java -cp "target/test-classes:target/classes:$(cat target/cp.txt)" \
 *   com.traceability.billing.kashier.KashierContractCheck
 * </pre>
 * Each run creates one unpaid 1.00 EGP test session (it expires after 30 minutes).
 */
public final class KashierContractCheck {

    public static void main(String[] args) {
        ((Logger) LoggerFactory.getLogger(KashierClient.class)).setLevel(Level.INFO);   // no bodies, even sanitized
        String mid = env("KASHIER_TEST_MERCHANT_ID");
        String pay = env("KASHIER_TEST_PAYMENT_API_KEY");
        String secret = env("KASHIER_TEST_SECRET_KEY");
        if (!secret.startsWith(KashierMode.TEST.secretKeyPrefix())) {
            System.out.println("refused: KASHIER_TEST_SECRET_KEY does not start with ksk_test_");
            System.exit(2);
        }
        KashierConfig config = new KashierConfig(KashierMode.TEST, mid, pay, secret, KashierAmount.DEFAULT_MAX_MINOR,
                URI.create("https://example.invalid/api/v1/billing/kashier/webhook"),
                URI.create("https://example.invalid/billing/return"), Duration.ofSeconds(5), Duration.ofSeconds(20));
        KashierClient client = new KashierClient(config);
        String ref = "traced-contract-" + UUID.randomUUID().toString().substring(0, 8);

        try {
            KashierClient.Session s = client.createSession(new KashierClient.SessionRequest(
                    KashierAmount.ofMinor(100), ref, "traced-contract-customer", null,
                    Instant.now().plus(Duration.ofMinutes(30)), "Traced contract check"));
            System.out.println("createSession: OK (session id present: " + (s.sessionId() != null)
                    + ", url on kashier.io: " + s.sessionUrl().getHost().endsWith("kashier.io") + ")");
        } catch (KashierException e) {
            System.out.println("createSession: " + e.getMessage());
        }
        try {
            KashierClient.OrderLookup l = client.getOrderByReference(ref);
            System.out.println("getOrderByReference: " + l.outcome()
                    + (l.order() == null ? "" : " status=" + l.order().status()));
        } catch (KashierException e) {
            System.out.println("getOrderByReference: " + e.getMessage());
        }
    }

    private static String env(String name) {
        String v = System.getenv(name);
        if (v == null || v.isBlank()) {
            System.out.println("refused: " + name + " is not set");
            System.exit(2);
        }
        return v.trim();
    }
}
