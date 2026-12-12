package com.traceability.inventory;

import org.junit.jupiter.api.Test;

import java.util.EnumSet;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Every piece status has an "is it at its location" decision (approved 2026-12-12, location archive guard fix): a status
 * added later without one fails the build here. Revert check: remove a status from both sets → o1 red.
 */
class LocationOccupancyStatusTest {

    @Test
    void o1_everyStatusIsClassifiedExactlyOnce() {
        for (PieceStatus s : PieceStatus.values()) {
            boolean at = LocationOccupancy.AT_LOCATION.contains(s);
            boolean notAt = LocationOccupancy.NOT_AT_LOCATION.contains(s);
            assertThat(at ^ notAt).as("at-location decision for " + s).isTrue();
        }
    }

    @Test
    void o2_theApprovedTable() {
        assertThat(LocationOccupancy.AT_LOCATION).isEqualTo(EnumSet.of(
            PieceStatus.AVAILABLE, PieceStatus.RESERVED, PieceStatus.PACKED, PieceStatus.AWAITING_PICKUP,
            PieceStatus.RETURN_PENDING_INSPECTION, PieceStatus.DAMAGED, PieceStatus.ON_HOLD, PieceStatus.OUT_ON_TRANSFER,
            PieceStatus.TRANSFERRED_OUT, PieceStatus.PLAN_HELD));
        assertThat(LocationOccupancy.NOT_AT_LOCATION).isEqualTo(EnumSet.of(
            PieceStatus.WITH_COURIER, PieceStatus.DELIVERED, PieceStatus.RETURN_IN_TRANSIT, PieceStatus.SOLD,
            PieceStatus.VOIDED, PieceStatus.LOST, PieceStatus.DESTROYED));
    }

    @Test
    void o3_theSqlNamesExactlyTheAtLocationStatuses() {
        Set<String> inSql = Set.of(LocationOccupancy.AT_LOCATION_STATUSES_SQL.replace("'", "").split(",\\s*"));
        assertThat(inSql).isEqualTo(LocationOccupancy.AT_LOCATION.stream().map(s -> s.db).collect(Collectors.toSet()));
        assertThat(LocationOccupancy.atLocationSql("p")).isEqualTo("p.status IN (" + LocationOccupancy.AT_LOCATION_STATUSES_SQL + ")");
    }

    /** Deliberately NOT the billing set: the two differ exactly where the bug was. */
    @Test
    void o4_notThePlanLimitSet() {
        assertThat(LocationOccupancy.AT_LOCATION).isNotEqualTo(PieceStatus.COUNTS_TOWARD_LIMIT)
            .contains(PieceStatus.TRANSFERRED_OUT, PieceStatus.PLAN_HELD)
            .doesNotContain(PieceStatus.LOST, PieceStatus.DESTROYED);
    }
}
