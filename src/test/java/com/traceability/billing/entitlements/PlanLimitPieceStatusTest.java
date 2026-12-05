package com.traceability.billing.entitlements;

import com.traceability.inventory.PieceStatus;
import org.junit.jupiter.api.Test;

import java.util.EnumSet;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Kashier S6b — every piece status has a plan-limit decision (approved Step 0 table): a status added later without one
 * fails the build here. Revert check: remove a status from both sets → p1 red.
 */
class PlanLimitPieceStatusTest {

    @Test
    void p1_everyStatusIsClassifiedExactlyOnce() {
        for (PieceStatus s : PieceStatus.values()) {
            boolean counted = PieceStatus.COUNTS_TOWARD_LIMIT.contains(s);
            boolean notCounted = PieceStatus.NOT_COUNTED_TOWARD_LIMIT.contains(s);
            assertThat(counted ^ notCounted).as("plan-limit decision for " + s).isTrue();
        }
    }

    @Test
    void p2_theApprovedTable() {
        assertThat(PieceStatus.COUNTS_TOWARD_LIMIT).isEqualTo(EnumSet.of(
            PieceStatus.AVAILABLE, PieceStatus.RESERVED, PieceStatus.PACKED, PieceStatus.AWAITING_PICKUP,
            PieceStatus.RETURN_PENDING_INSPECTION, PieceStatus.DAMAGED, PieceStatus.ON_HOLD, PieceStatus.OUT_ON_TRANSFER,
            PieceStatus.LOST, PieceStatus.DESTROYED));
        assertThat(PieceStatus.NOT_COUNTED_TOWARD_LIMIT).isEqualTo(EnumSet.of(
            PieceStatus.WITH_COURIER, PieceStatus.DELIVERED, PieceStatus.RETURN_IN_TRANSIT, PieceStatus.SOLD,
            PieceStatus.TRANSFERRED_OUT, PieceStatus.VOIDED, PieceStatus.PLAN_HELD));
    }

    @Test
    void p3_theCountQueryNamesExactlyTheCountedStatuses() {
        Set<String> inSql = Set.of(PlanUsage.COUNTED_STATUSES_SQL.replace("'", "").split(",\\s*"));
        Set<String> expected = PieceStatus.COUNTS_TOWARD_LIMIT.stream()
            .map(s -> s.db).collect(Collectors.toSet());
        assertThat(inSql).isEqualTo(expected);
        assertThat(PlanUsage.countedPieceSql("p")).contains("p.status IN (").contains(PlanUsage.COUNTED_STATUSES_SQL);
    }
}
