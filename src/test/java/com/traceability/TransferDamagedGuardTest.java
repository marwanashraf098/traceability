package com.traceability;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Damaged pieces on transfers (B1, approved by Marawan 2026-12-01; B3 2026-12-01) — the ledger edge damaged →
 * out_on_transfer has exactly TWO named callers (source scan of src/main/java): TransferService.claimAndSend (the send)
 * and TransferService.returnScanOut (B3: a bring-back of a piece moved damaged one-way), each writing
 * transfer_pieces.status_at_send in the same transaction. And status_at_send is written only by those two.
 */
class TransferDamagedGuardTest {

    private static final Pattern EDGE = Pattern.compile("PieceStatus\\.DAMAGED\\s*,\\s*PieceStatus\\.OUT_ON_TRANSFER");

    private static List<String> filesMatching(Pattern p) throws IOException {
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            return files.filter(f -> f.toString().endsWith(".java"))
                .filter(f -> {
                    try { return p.matcher(Files.readString(f)).find(); }
                    catch (IOException e) { throw new RuntimeException(e); }
                })
                .map(f -> f.getFileName().toString())
                .sorted()
                .toList();
        }
    }

    @Test
    void g1_theEdge_isInTheLedgersAllowedSet() throws IOException {
        String ledger = Files.readString(Path.of("src/main/java/com/traceability/inventory/InventoryLedger.java"));
        assertThat(ledger).contains("\"damaged:out_on_transfer\"");
    }

    @Test
    void g2_theEdge_hasTwoCallers_claimAndSend_and_returnScanOut() throws IOException {
        assertThat(filesMatching(EDGE)).containsExactly("TransferService.java");
        String src = Files.readString(Path.of("src/main/java/com/traceability/inventory/TransferService.java"));
        Matcher m = EDGE.matcher(src);
        List<String> callers = new java.util.ArrayList<>();
        while (m.find()) callers.add(enclosingMethod(src, m.start()));
        assertThat(callers).containsExactly("claimAndSend", "returnScanOut");
        // claimAndSend: the overload that takes sentDamaged.
        int send = src.lastIndexOf("private Claimed claimAndSend(", src.indexOf("PieceStatus.DAMAGED, PieceStatus.OUT_ON_TRANSFER"));
        assertThat(src.substring(send, src.indexOf("PieceStatus.DAMAGED, PieceStatus.OUT_ON_TRANSFER"))).contains("boolean sentDamaged");
    }

    /** The name of the method declaration that encloses {@code at} (the last declaration line starting before it). */
    private static String enclosingMethod(String src, int at) {
        Matcher decl = Pattern.compile("\\n    (?:private|public|protected|static)[^\\n=;]*?\\s(\\w+)\\(").matcher(src.substring(0, at));
        String name = null;
        while (decl.find()) name = decl.group(1);
        return name;
    }

    @Test
    void g3_statusAtSend_writtenOnlyByClaimAndSend_andReturnScanOut() throws IOException {
        assertThat(filesMatching(Pattern.compile("(?i)INSERT\\s+INTO\\s+transfer_pieces[^;]*status_at_send|SET\\s+status_at_send")))
            .containsExactly("TransferService.java");
        String src = Files.readString(Path.of("src/main/java/com/traceability/inventory/TransferService.java"));
        Matcher w = Pattern.compile("INSERT INTO transfer_pieces \\([^)]*status_at_send").matcher(src);
        List<String> writers = new java.util.ArrayList<>();
        while (w.find()) writers.add(enclosingMethod(src, w.start()));
        assertThat(writers).containsExactly("claimAndSend", "returnScanOut");
        assertThat(src).doesNotContainPattern("(?i)SET\\s+status_at_send");
    }
}
