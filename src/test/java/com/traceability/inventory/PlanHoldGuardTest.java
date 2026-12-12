package com.traceability.inventory;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Kashier S7b (Q11, approved 2026-12-05) — a piece enters and leaves {@code plan_held} ONLY through the keep step
 * ({@code billing.keep.PlanKeep}: available → plan_held at a boundary, plan_held → available on an upgrade). The stock
 * take's plan_held → lost goes through the generic ledger call with the live status (no Shopify write) — it never names
 * the status. Source scan of src/main/java:
 *   g1 a ledger transition naming PieceStatus.PLAN_HELD appears only in PlanKeep.java (exactly two calls)
 *   g2 PieceStatus.PLAN_HELD is named only where it is read / refused (PlanKeep, PieceAdjustService, PieceStatus,
 *      LocationOccupancy — read-only classification)
 *   g3 no raw SQL writes the plan_held status onto pieces (InventoryLedger is the only piece-status writer)
 *   g4 the ledger edges are exactly available:plan_held, plan_held:available, plan_held:lost
 */
class PlanHoldGuardTest {

    private static final Path MAIN = Paths.get("src/main/java");

    private record Hit(String file, int line, String text) {}

    private static List<Hit> scan(Pattern p) throws IOException {
        List<Hit> hits = new ArrayList<>();
        try (Stream<Path> files = Files.walk(MAIN)) {
            for (Path f : files.filter(x -> x.toString().endsWith(".java")).toList()) {
                List<String> lines = Files.readAllLines(f);
                for (int i = 0; i < lines.size(); i++) {
                    if (p.matcher(lines.get(i)).find()) hits.add(new Hit(f.getFileName().toString(), i + 1, lines.get(i).trim()));
                }
            }
        }
        return hits;
    }

    @Test
    void g1_onlyPlanKeepTransitionsIntoOrOutOfPlanHeld() throws IOException {
        List<Hit> hits = scan(Pattern.compile("transition\\([^;]*PieceStatus\\.PLAN_HELD"));
        assertThat(hits).extracting(Hit::file).containsOnly("PlanKeep.java");
        assertThat(hits).hasSize(2);
    }

    @Test
    void g2_planHeldNamedOnlyWhereReadOrRefused() throws IOException {
        assertThat(scan(Pattern.compile("PieceStatus\\.PLAN_HELD\\b"))).extracting(Hit::file)
            .allMatch(f -> List.of("PlanKeep.java", "PieceAdjustService.java",
                // LocationOccupancy.java: read-only classification: names PLAN_HELD as at-location; must never set or
                // clear PLAN_HELD. Transitions stay in PlanKeep / PieceAdjustService.
                "LocationOccupancy.java").contains(f));
    }

    @Test
    void g3_noRawSqlWritesPlanHeld() throws IOException {
        Pattern write = Pattern.compile("(?i)SET\\s+status\\s*=\\s*'plan_held'");
        assertThat(scan(write)).isEmpty();
    }

    @Test
    void g4_ledgerEdgesAreExactlyTheApprovedThree() throws IOException {
        String src = Files.readString(MAIN.resolve("com/traceability/inventory/InventoryLedger.java"));
        var m = Pattern.compile("\"([a-z_]+:[a-z_]+)\"").matcher(src);
        List<String> edges = new ArrayList<>();
        while (m.find()) if (m.group(1).contains("plan_held")) edges.add(m.group(1));
        assertThat(edges).containsExactlyInAnyOrder("available:plan_held", "plan_held:available", "plan_held:lost");
    }
}
