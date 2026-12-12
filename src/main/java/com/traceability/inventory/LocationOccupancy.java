package com.traceability.inventory;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * THE rule for "is this piece physically at, or on its way to, the location named by {@code pieces.current_location_id}"
 * (approved by Marawan 2026-12-12, location archive guard fix). {@code current_location_id} is never cleared when a piece
 * ships, is sold or is written off, so a location query must always filter by status — this is the status set.
 * <ul>
 *   <li>At the location: in stock, allocated, packed, waiting for the courier, back and not inspected yet, damaged, on
 *       hold, held by the plan ({@code plan_held} — on the shelf, put aside), moved here one way
 *       ({@code transferred_out} — real stock here; "Bring back" returns it), and on a transfer to it
 *       ({@code out_on_transfer} — a scan moves {@code current_location_id} to the destination at once).</li>
 *   <li>Not at the location: with the courier, at the customer, on its way back from a customer, sold, voided, and
 *       written off (lost, destroyed).</li>
 * </ul>
 * <b>Deliberately separate from {@link PieceStatus#COUNTS_TOWARD_LIMIT}</b>, which answers a billing question (what the
 * plan's piece limit counts — lost / destroyed count there, transferred_out / plan_held don't). Never reuse one for the
 * other: the archive guard did, and blocked a location on written-off pieces while missing the stock moved there
 * (prod Allshades / Lokaminia, 2026-12-12).
 * <p>
 * Every status is in exactly one of {@link #AT_LOCATION} and {@link #NOT_AT_LOCATION} (LocationOccupancyStatusTest — a new
 * status fails the build until it is classified). Known, intended differences elsewhere (not this rule):
 * {@link StockTakeService#PHYSICALLY_PRESENT_STATUSES_SQL} (what a count expects on the shelf — no transferred_out /
 * out_on_transfer) and {@code InventoryStockController.AT_OTHER_LOCATION_STATUSES_SQL} (good stock only).
 * <p>
 * Used by: the "Archive location" guard ({@code LocationController.archive}) and the piece count shown with a location's
 * blockers ({@code LocationBlockers.piecesHere}).
 */
public final class LocationOccupancy {

    private LocationOccupancy() {}

    public static final Set<PieceStatus> AT_LOCATION = Collections.unmodifiableSet(EnumSet.of(
        PieceStatus.AVAILABLE, PieceStatus.RESERVED, PieceStatus.PACKED, PieceStatus.AWAITING_PICKUP,
        PieceStatus.RETURN_PENDING_INSPECTION, PieceStatus.DAMAGED, PieceStatus.ON_HOLD, PieceStatus.OUT_ON_TRANSFER,
        PieceStatus.TRANSFERRED_OUT, PieceStatus.PLAN_HELD));

    /** The complement of {@link #AT_LOCATION}, written out so a new status must be placed on purpose. */
    public static final Set<PieceStatus> NOT_AT_LOCATION = Collections.unmodifiableSet(EnumSet.of(
        PieceStatus.WITH_COURIER, PieceStatus.DELIVERED, PieceStatus.RETURN_IN_TRANSIT, PieceStatus.SOLD,
        PieceStatus.VOIDED, PieceStatus.LOST, PieceStatus.DESTROYED));

    /** {@link #AT_LOCATION} as SQL literals: {@code 'available', 'reserved', …} (declaration order). */
    public static final String AT_LOCATION_STATUSES_SQL = AT_LOCATION.stream()
        .map(s -> "'" + s.db + "'").collect(Collectors.joining(", "));

    /** {@code <p>.status IN (…)} for a pieces alias. */
    public static String atLocationSql(String p) {
        return p + ".status IN (" + AT_LOCATION_STATUSES_SQL + ")";
    }

    /** The pieces at a location: all of them, and how many of those were moved there one way (transferred_out). */
    public record Count(long pieces, long transferredOut) {}

    /** Counts the pieces at {@code locationId} by this rule. Caller's connection, tenant explicit (and RLS). */
    public static Count count(JdbcTemplate jdbc, UUID tenantId, UUID locationId) {
        return jdbc.queryForObject(
            "SELECT count(*) AS pieces, count(*) FILTER (WHERE p.status = 'transferred_out') AS transferred_out " +
            "FROM pieces p WHERE p.tenant_id = ? AND p.current_location_id = ? AND " + atLocationSql("p"),
            (rs, i) -> new Count(rs.getLong("pieces"), rs.getLong("transferred_out")), tenantId, locationId);
    }
}
