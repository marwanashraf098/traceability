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
 * Damaged pieces on transfers (B1, approved by Marawan 2026-12-01) — the ledger edge damaged → out_on_transfer has ONE
 * caller, TransferService.claimAndSend (source scan of src/main/java), which writes transfer_pieces.status_at_send in
 * the same transaction. And status_at_send is written only there.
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
    void g2_theEdge_hasOneCaller_insideClaimAndSend() throws IOException {
        assertThat(filesMatching(EDGE)).containsExactly("TransferService.java");
        String src = Files.readString(Path.of("src/main/java/com/traceability/inventory/TransferService.java"));
        Matcher m = EDGE.matcher(src);
        int n = 0;
        while (m.find()) {
            n++;
            // The enclosing method is the claimAndSend overload that takes sentDamaged.
            int method = src.lastIndexOf("private Claimed claimAndSend(", m.start());
            assertThat(method).as("the edge is used inside claimAndSend").isGreaterThan(0);
            String between = src.substring(method, m.start());
            assertThat(between).as("no other method starts between claimAndSend and the edge")
                .doesNotContainPattern("\\n    (private|public|protected|static)[^\\n]*\\(");
            assertThat(between).contains("boolean sentDamaged");
        }
        assertThat(n).isEqualTo(1);
    }

    @Test
    void g3_statusAtSend_writtenOnlyByClaimAndSend() throws IOException {
        assertThat(filesMatching(Pattern.compile("(?i)INSERT\\s+INTO\\s+transfer_pieces[^;]*status_at_send|SET\\s+status_at_send")))
            .containsExactly("TransferService.java");
        String src = Files.readString(Path.of("src/main/java/com/traceability/inventory/TransferService.java"));
        assertThat(Pattern.compile("status_at_send, created_at").matcher(src).results().count()).isEqualTo(1);
        assertThat(src).doesNotContainPattern("(?i)SET\\s+status_at_send");
    }
}
