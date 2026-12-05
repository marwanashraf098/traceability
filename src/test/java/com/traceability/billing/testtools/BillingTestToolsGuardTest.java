package com.traceability.billing.testtools;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Billing test tools — source scans. g1: the test-only subscription writer methods (testReanchor, testSetPastDueSince,
 * testSetTrialEnd) are called only from billing.testtools. g2: the tools never charge, refund or touch Shopify — no
 * payWithToken / refund / Shopify gateway in the package. g3: the tools never use the owner pool for a write — the
 * one DataSource they take only builds the card-expiry job (whose cross-tenant scan() is never called).
 */
class BillingTestToolsGuardTest {

    static final Path MAIN = Path.of("src/main/java");
    static final Path PKG = MAIN.resolve("com/traceability/billing/testtools");

    @Test
    void g1_testWriterMethods_calledOnlyFromTestTools() throws IOException {
        List<String> offenders = new ArrayList<>();
        try (Stream<Path> s = Files.walk(MAIN)) {
            for (Path p : s.filter(f -> f.toString().endsWith(".java")).toList()) {
                if (p.startsWith(PKG) || p.endsWith("BillingSubscriptionWriter.java")) continue;
                String src = Files.readString(p);
                for (String m : new String[] {".testReanchor(", ".testSetPastDueSince(", ".testSetTrialEnd("}) {
                    if (src.contains(m)) offenders.add(p + " " + m);
                }
            }
        }
        assertThat(offenders).isEmpty();
    }

    @Test
    void g2_noChargeRefundOrShopifyInTheTools() throws IOException {
        try (Stream<Path> s = Files.walk(PKG)) {
            for (Path p : s.filter(f -> f.toString().endsWith(".java")).toList()) {
                String src = Files.readString(p);
                assertThat(src).as(p.toString())
                    .doesNotContain("payWithToken").doesNotContain(".refund(").doesNotContain("BillingRenewalKashier")
                    .doesNotContain("ShopifyGateway").doesNotContain("integrations.shopify").doesNotContain("InventoryLedger");
            }
        }
    }

    @Test
    void g3_ownerPool_onlyForTheCardExpiryJobConstructor() throws IOException {
        String src = Files.readString(PKG.resolve("BillingTestTools.java"));
        assertThat(src.split("ownerDs", -1).length - 1).as("ownerDs: the parameter + the job constructor").isEqualTo(2);
        assertThat(src).doesNotContain("new JdbcTemplate(").doesNotContain("cardExpiry.scan(")
            .doesNotContain("cardExpiry.run(");
    }
}
