package com.traceability.billing.plan;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Kashier S7a source guards (partner rule: no refunds, a cancel / downgrade never returns money).
 * g1: nothing in src/main calls Kashier's refund — a cancel, a downgrade or a close-billing never refunds.
 * g2: the billing/plan package writes billing_subscriptions only through BillingSubscriptionWriter (BillingSchemaTest.w1
 *     covers all of src/main; this keeps the plan package's own claim explicit).
 * g3: the plan package's only pay path is BillingRenewalKashier.pay (never createSession / payWithToken directly).
 */
class PlanChangeGuardTest {

    static final Path MAIN = Path.of("src/main/java");
    static final Path PLAN = MAIN.resolve("com/traceability/billing/plan");

    @Test
    void g1_noRefundCallerAnywhere() throws IOException {
        Pattern call = Pattern.compile("\\.refund\\s*\\(");
        assertThat(filesMatching(MAIN, call)).as("a caller of KashierClient.refund").isEmpty();
    }

    @Test
    void g2_planPackage_neverWritesSubscriptionsDirectly() throws IOException {
        Pattern write = Pattern.compile("(?i)(UPDATE|INSERT\\s+INTO|DELETE\\s+FROM)\\s+billing_subscriptions\\b");
        assertThat(filesMatching(PLAN, write)).isEmpty();
    }

    @Test
    void g3_planPackage_paysOnlyThroughTheRenewalSeam() throws IOException {
        Pattern direct = Pattern.compile("\\.(payWithToken|createSession)\\s*\\(");
        assertThat(filesMatching(PLAN, direct)).isEmpty();
        assertThat(filesMatching(PLAN, Pattern.compile("kashier\\.pay\\s*\\(")))
            .extracting(p -> p.getFileName().toString()).containsExactly("BillingPlanChangeService.java");
    }

    static List<Path> filesMatching(Path root, Pattern p) throws IOException {
        try (Stream<Path> s = Files.walk(root)) {
            return s.filter(f -> f.toString().endsWith(".java")).filter(f -> {
                try {
                    return p.matcher(Files.readString(f, StandardCharsets.UTF_8)).find();
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            }).toList();
        }
    }
}
