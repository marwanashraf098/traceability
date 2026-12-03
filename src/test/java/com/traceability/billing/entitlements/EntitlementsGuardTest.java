package com.traceability.billing.entitlements;

import com.traceability.billing.BillingRollout;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Kashier S6b — source guards: ONE reader of the plan catalog's limits / features ({@link Entitlements}); the limit
 * checks are called only at the approved "add" sites (never packing, returns, pickups, transfers, stock take); and
 * Entitlements fails OPEN. Revert checks: a second reader of {@code billing_plans} limits → g1 red; a guard call added to
 * e.g. PickupSessionService → g2 red; effective() without its catch → f1 red.
 */
class EntitlementsGuardTest {

    static final Path MAIN = Path.of("src/main/java");

    @Test
    void g1_onlyEntitlementsReadsThePlanCatalogsLimitsAndFeatures() throws IOException {
        Set<String> readers = new TreeSet<>();
        Pattern cols = Pattern.compile("\\b(limits|features)\\b");
        for (Path p : javaFiles()) {
            for (String stmt : sqlStatements(Files.readString(p))) {
                String low = stmt.toLowerCase();
                if (low.contains("billing_plans") && cols.matcher(low).find()) readers.add(MAIN.relativize(p).toString());
            }
        }
        assertThat(readers).containsExactly("com/traceability/billing/entitlements/Entitlements.java");
    }

    @Test
    void g2_theLimitChecksAreCalledOnlyAtTheApprovedAddSites() throws IOException {
        Map<String, Set<String>> calls = new TreeMap<>();
        Pattern call = Pattern.compile("\\.(checkPieces|checkUsers|checkLocations|requireFeature|pieceWarning)\\(");
        for (Path p : javaFiles()) {
            String rel = MAIN.relativize(p).toString();
            if (rel.startsWith("com/traceability/billing/entitlements/")) continue;
            var m = call.matcher(Files.readString(p));
            while (m.find()) calls.computeIfAbsent(rel, k -> new TreeSet<>()).add(m.group(1));
        }
        assertThat(calls).isEqualTo(Map.of(
            "com/traceability/inventory/ReceivingService.java", Set.of("checkPieces", "pieceWarning"),
            "com/traceability/labels/FactoryReceivingService.java", Set.of("checkPieces"),
            "com/traceability/account/UserService.java", Set.of("checkUsers"),
            "com/traceability/bazar/BazarSellerService.java", Set.of("checkUsers"),
            "com/traceability/inventory/LocationController.java", Set.of("checkLocations"),
            "com/traceability/bazar/BazarService.java", Set.of("checkLocations", "requireFeature")));
    }

    @Test
    void f1_effective_failsOpen() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(anyString(), any(Class.class), any())).thenThrow(new IllegalStateException("db down"));
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenThrow(new IllegalStateException("db down"));
        when(jdbc.queryForObject(anyString(), any(Class.class), any(Object[].class)))
            .thenThrow(new IllegalStateException("db down"));
        Entitlements e = new Entitlements(jdbc, mock(BillingRollout.class), mock(PlatformTransactionManager.class));
        Entitlements.Effective eff = e.effective(UUID.randomUUID());
        assertThat(eff.source()).isEqualTo(Entitlements.SOURCE_ERROR);
        assertThat(eff.limits().any()).isFalse();
        assertThat(eff.features().analytics()).isTrue();
        assertThat(eff.features().bazarPos()).isTrue();
    }

    /** Every SQL statement of a source file: a text block, or adjacent string literals joined by {@code +}. */
    static List<String> sqlStatements(String src) {
        List<String> out = new java.util.ArrayList<>();
        var m = Pattern.compile("\"\"\"[\\s\\S]*?\"\"\"|\"(?:[^\"\\\\\\n]|\\\\.)*\"(?:\\s*\\+\\s*\"(?:[^\"\\\\\\n]|\\\\.)*\")*")
            .matcher(src);
        while (m.find()) out.add(m.group());
        return out;
    }

    static List<Path> javaFiles() throws IOException {
        try (Stream<Path> s = Files.walk(MAIN)) {
            return s.filter(p -> p.toString().endsWith(".java")).toList();
        }
    }
}
