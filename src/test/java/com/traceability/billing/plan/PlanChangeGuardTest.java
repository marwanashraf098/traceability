package com.traceability.billing.plan;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Kashier S7a source guards (partner rule: no refunds, a cancel / downgrade never returns money).
 * g1: nothing in src/main calls Kashier's refund — a cancel, a downgrade or a close-billing never refunds.
 * g2: the billing/plan package writes billing_subscriptions only through BillingSubscriptionWriter (BillingSchemaTest.w1
 *     covers all of src/main; this keeps the plan package's own claim explicit).
 * g3: the plan package's only pay path is BillingRenewalKashier.pay (never payWithToken directly); the one
 *     createSession is the hosted upgrade's call through the checkout's BillingKashier seam (2026-12-11).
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
        assertThat(g3Violations(sources(PLAN))).isEmpty();
        assertThat(filesMatching(PLAN, Pattern.compile("kashier\\.pay\\s*\\(")))
            .extracting(p -> p.getFileName().toString()).containsExactly("BillingPlanChangeService.java");
    }

    /**
     * g3 negative (2026-12-11): the hosted-upgrade allowance is exactly ONE {@code sessions.createSession(} in
     * BillingPlanChangeService, where {@code sessions} is the checkout's BillingKashier seam. Anything else still fails.
     */
    @Test
    void g3_negative_anyOtherCreateSessionStillFails() {
        String seam = "private com.traceability.billing.checkout.BillingKashier sessions;\n";
        String allowed = seam + "x = sessions.createSession(req);\n";
        assertThat(g3Violations(Map.of("BillingPlanChangeService.java", allowed))).isEmpty();
        // another receiver in the allowed file (e.g. the raw KashierClient)
        assertThat(g3Violations(Map.of("BillingPlanChangeService.java", allowed + "y = client.createSession(req);\n")))
            .isNotEmpty();
        // a second call through the seam in the allowed file
        assertThat(g3Violations(Map.of("BillingPlanChangeService.java", allowed + "z = sessions.createSession(req);\n")))
            .isNotEmpty();
        // 'sessions' that is not the BillingKashier seam
        assertThat(g3Violations(Map.of("BillingPlanChangeService.java",
            "private KashierClient sessions;\nx = sessions.createSession(req);\n"))).isNotEmpty();
        // the seam called from any other file in the package
        assertThat(g3Violations(Map.of("PlanChangeRules.java", allowed))).isNotEmpty();
        // payWithToken directly, anywhere
        assertThat(g3Violations(Map.of("BillingPlanChangeService.java", allowed + "k.payWithToken(a);\n"))).isNotEmpty();
    }

    static final Pattern CREATE_SESSION = Pattern.compile("\\.createSession\\s*\\(");
    static final Pattern SEAM_CALL = Pattern.compile("\\bsessions\\.createSession\\s*\\(");
    static final Pattern SEAM_FIELD =
        Pattern.compile("\\b(?:com\\.traceability\\.billing\\.checkout\\.)?BillingKashier\\s+sessions\\s*;");

    /** File names in the plan package that break g3. */
    static List<String> g3Violations(Map<String, String> files) {
        return files.entrySet().stream().filter(e -> {
            String src = e.getValue();
            if (Pattern.compile("\\.payWithToken\\s*\\(").matcher(src).find()) return true;
            long all = CREATE_SESSION.matcher(src).results().count();
            if (all == 0) return false;
            boolean seamOk = e.getKey().equals("BillingPlanChangeService.java")
                && SEAM_FIELD.matcher(src).find()
                && all == 1 && SEAM_CALL.matcher(src).results().count() == 1;
            return !seamOk;
        }).map(Map.Entry::getKey).sorted().toList();
    }

    static Map<String, String> sources(Path root) throws IOException {
        try (Stream<Path> s = Files.walk(root)) {
            return s.filter(f -> f.toString().endsWith(".java")).collect(Collectors.toMap(
                f -> f.getFileName().toString(), f -> {
                    try {
                        return Files.readString(f, StandardCharsets.UTF_8);
                    } catch (IOException e) {
                        throw new IllegalStateException(e);
                    }
                }));
        }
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
