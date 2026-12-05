package com.traceability.admin.merchants;

import java.time.Duration;
import java.time.Instant;

/**
 * Super admin A3a — THE merchant activity status (the Merchants list's Status column and its filter tiles). Pure: no
 * database, no clock of its own ({@code now} is passed in), so every rule is unit-tested ({@code ActivityStatusTest}).
 *
 * <p><b>Precedence</b> — the first rule that matches wins:
 * <ol>
 *   <li>{@link Status#TEST} — the founder's {@code is_test} flag, the public demo tenant ({@code is_demo}) or a
 *       simulated-courier review tenant. Never counted as a real merchant whatever else is true.</li>
 *   <li>{@link Status#SHOPIFY_DISCONNECTED} — the tenant has had a Shopify store and none is connected now (every row
 *       disconnected / errored / needing re-auth). Ranked above Active: a disconnected store stops orders arriving,
 *       which is the thing to act on even while the warehouse is still scanning.</li>
 *   <li>{@link Status#ACTIVE} — a packing or pick scan ({@code scan}, {@code pack}, {@code handover},
 *       {@code handed_to_courier}) within {@link #ACTIVE_WINDOW}.</li>
 *   <li>{@link Status#WENT_QUIET} — had warehouse activity once, none within {@link #QUIET_AFTER}.</li>
 *   <li>{@link Status#RECEIVING} — has barcoded pieces (or warehouse activity within {@link #QUIET_AFTER}) but no
 *       packing within {@link #ACTIVE_WINDOW}.</li>
 *   <li>{@link Status#INTEGRATED_ONLY} — a Shopify store is connected, nothing in the warehouse yet.</li>
 *   <li>{@link Status#SIGNED_UP_ONLY} — everything else.</li>
 * </ol>
 * Activity between {@link #ACTIVE_WINDOW} and {@link #QUIET_AFTER} without packing reads as Receiving (still busy in
 * the warehouse, not yet quiet).
 */
public final class ActivityStatus {

    private ActivityStatus() {}

    /** A pick / pack scan within this window = Active. */
    public static final Duration ACTIVE_WINDOW = Duration.ofDays(7);
    /** No warehouse activity for this long (after some) = Went quiet. */
    public static final Duration QUIET_AFTER = Duration.ofDays(14);
    /** Junk hint: signed up longer ago than this and never any activity. */
    public static final Duration JUNK_AFTER = Duration.ofDays(14);

    public enum Status {
        TEST("test", "Test / demo"),
        SHOPIFY_DISCONNECTED("shopify_disconnected", "Shopify disconnected"),
        ACTIVE("active", "Active"),
        WENT_QUIET("went_quiet", "Went quiet"),
        RECEIVING("receiving", "Receiving stock"),
        INTEGRATED_ONLY("integrated_only", "Integrated only"),
        SIGNED_UP_ONLY("signed_up_only", "Signed up only");

        public final String wire;
        public final String label;

        Status(String wire, String label) {
            this.wire = wire;
            this.label = label;
        }
    }

    /**
     * The facts the status is decided from.
     *
     * @param test             founder flag is_test, is_demo or a simulated courier
     * @param storeEver        the tenant has at least one Shopify store row (any status)
     * @param storeConnected   at least one store row is 'connected'
     * @param pieces           barcoded pieces (any status)
     * @param lastActivityAt   newest warehouse piece event (receive, scan, pack, return, restock, adjust…), or null
     * @param lastPackingAt    newest pick / pack scan, or null
     */
    public record Signals(boolean test, boolean storeEver, boolean storeConnected, long pieces,
                          Instant lastActivityAt, Instant lastPackingAt) {}

    public static Status classify(Signals s, Instant now) {
        if (s.test()) return Status.TEST;
        if (s.storeEver() && !s.storeConnected()) return Status.SHOPIFY_DISCONNECTED;
        if (within(s.lastPackingAt(), ACTIVE_WINDOW, now)) return Status.ACTIVE;
        if (s.lastActivityAt() != null && !within(s.lastActivityAt(), QUIET_AFTER, now)) return Status.WENT_QUIET;
        if (s.pieces() > 0 || s.lastActivityAt() != null) return Status.RECEIVING;
        if (s.storeConnected()) return Status.INTEGRATED_ONLY;
        return Status.SIGNED_UP_ONLY;
    }

    /** Junk hint: signed up more than {@link #JUNK_AFTER} ago, never any warehouse activity, no pieces. */
    public static boolean noActivityAfterSignup(Instant createdAt, Signals s, Instant now) {
        return createdAt != null && createdAt.isBefore(now.minus(JUNK_AFTER))
                && s.lastActivityAt() == null && s.pieces() == 0;
    }

    private static boolean within(Instant at, Duration window, Instant now) {
        return at != null && !at.isBefore(now.minus(window));
    }
}
