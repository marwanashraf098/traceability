package com.traceability.inventory;

/** Mirrors the piece_status SQL enum. Use .db to get the lowercase value for JDBC casts. */
public enum PieceStatus {

    AVAILABLE("available"),
    RESERVED("reserved"),
    PACKED("packed"),
    AWAITING_PICKUP("awaiting_pickup"),
    WITH_COURIER("with_courier"),
    DELIVERED("delivered"),
    RETURN_IN_TRANSIT("return_in_transit"),
    RETURN_PENDING_INSPECTION("return_pending_inspection"),
    DAMAGED("damaged"),
    LOST("lost"),
    DESTROYED("destroyed"),
    OUT_ON_TRANSFER("out_on_transfer"),
    SOLD("sold"),
    VOIDED("voided"),
    ON_HOLD("on_hold"),
    TRANSFERRED_OUT("transferred_out"),
    /**
     * Kashier S7b (V279, approved 2026-12-05) — a sellable piece put aside because the store's plan no longer covers it
     * ("Held by your plan"). Only {@code available} pieces become held (PlanKeep, at a plan boundary) and only an upgrade
     * releases them; a stock take may write one off as lost. Not sellable, not pickable, never sent on a transfer or a
     * bazar, and NOT counted toward the plan's piece limit.
     */
    PLAN_HELD("plan_held");

    /**
     * A piece in one of these has left Traced custody for its order: with the courier (or collected),
     * delivered, or on its way back / back but not yet inspected. Derived from the declaration order —
     * the courier / return lifecycle WITH_COURIER..RETURN_PENDING_INSPECTION stays contiguous
     * (OrderLineFreezeTest pins the set). Used by {@link OrderLineFreeze}.
     */
    public static final java.util.Set<PieceStatus> LEFT_CUSTODY =
        java.util.Collections.unmodifiableSet(java.util.EnumSet.range(WITH_COURIER, RETURN_PENDING_INSPECTION));

    /**
     * Kashier S6b — the pieces a plan's piece limit counts (approved 2026-12-03, S6 Step 0 table): every piece that is
     * physically ours — in stock, allocated, packed, waiting for the courier, back and not inspected yet, damaged, on
     * hold, away on a transfer / bazar / repair, and written off (lost, destroyed). Not counted: with the courier, at the
     * customer, on its way back, sold off-book, moved one-way out of Traced, voided. Every status is in exactly one of
     * this set and {@link #NOT_COUNTED_TOWARD_LIMIT} (PlanLimitPieceStatusTest — a new status without a decision fails
     * the build). The count query writes the list as SQL literals ({@code PlanUsage}).
     */
    public static final java.util.Set<PieceStatus> COUNTS_TOWARD_LIMIT = java.util.Collections.unmodifiableSet(
        java.util.EnumSet.of(AVAILABLE, RESERVED, PACKED, AWAITING_PICKUP, RETURN_PENDING_INSPECTION, DAMAGED, ON_HOLD,
            OUT_ON_TRANSFER, LOST, DESTROYED));

    /** Kashier S6b — the statuses the piece limit does NOT count (the complement of {@link #COUNTS_TOWARD_LIMIT}). */
    public static final java.util.Set<PieceStatus> NOT_COUNTED_TOWARD_LIMIT = java.util.Collections.unmodifiableSet(
        java.util.EnumSet.of(WITH_COURIER, DELIVERED, RETURN_IN_TRANSIT, SOLD, TRANSFERRED_OUT, VOIDED, PLAN_HELD));

    /** Lowercase value matching the PostgreSQL enum literal. */
    public final String db;

    PieceStatus(String db) {
        this.db = db;
    }

    public static PieceStatus fromDb(String s) {
        for (PieceStatus p : values()) {
            if (p.db.equals(s)) return p;
        }
        throw new IllegalArgumentException("Unknown piece status: " + s);
    }
}
