package com.traceability.admin;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Super admin A2b (approved 2026-12-05): {@code OrderDetailService.Scope.ADMIN_ALL_KINDS} reads every order kind —
 * portal pre-connect and Shopify-exchange shadow rows that merchant screens never show. It must be unreachable from
 * merchant code: only classes in {@code com.traceability.admin} (and the service that defines it) may name it. Merchant
 * controllers always go through the MERCHANT scope.
 */
class AdminAllKindsScopeGuardTest {

    private static final Path MAIN = Path.of("src/main/java/com/traceability");
    private static final Path DEFINER = MAIN.resolve("fulfillment/OrderDetailService.java");

    @Test
    void s1_onlyAdminPackageNamesAdminAllKinds() throws IOException {
        List<String> offenders;
        try (Stream<Path> files = Files.walk(MAIN)) {
            offenders = files.filter(f -> f.toString().endsWith(".java"))
                    .filter(f -> !f.equals(DEFINER))
                    .filter(f -> !f.startsWith(MAIN.resolve("admin")))
                    .filter(f -> {
                        try {
                            return Files.readString(f).contains("ADMIN_ALL_KINDS");
                        } catch (IOException e) {
                            throw new RuntimeException(e);
                        }
                    })
                    .map(f -> MAIN.relativize(f).toString())
                    .toList();
        }
        assertThat(offenders).as("only com.traceability.admin may name ADMIN_ALL_KINDS").isEmpty();
    }

    @Test
    void s2_theAdminPackageDoesUseIt_soTheScanIsLive() throws IOException {
        try (Stream<Path> files = Files.walk(MAIN.resolve("admin"))) {
            assertThat(files.filter(f -> f.toString().endsWith(".java")).anyMatch(f -> {
                try {
                    return Files.readString(f).contains("ADMIN_ALL_KINDS");
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            })).isTrue();
        }
        assertThat(Files.readString(DEFINER)).contains("ADMIN_ALL_KINDS");
    }

    @Test
    void s3_merchantControllerPassesMerchantScope() throws IOException {
        String svc = Files.readString(DEFINER);
        // The no-scope overloads the merchant controller calls default to MERCHANT.
        assertThat(svc).contains("return detail(orderId, Scope.MERCHANT);");
        assertThat(svc).contains("return timeline(orderId, Scope.MERCHANT);");
        String ctl = Files.readString(MAIN.resolve("fulfillment/OrderController.java"));
        assertThat(ctl).doesNotContain("Scope.ADMIN");
    }
}
