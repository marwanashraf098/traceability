package com.traceability.fulfillment;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * FR-7 / FR-11 — the ONE place display order status is decided. Both
 * {@link OrderController#list()} and {@link OrderController#detail(java.util.UUID)} must
 * route through {@link #derive}; no other code reads raw pipeline/shipment status for
 * display. Guarded the same way {@code PICKABLE_ORDERS_FILTER} is shared in
 * {@code FulfillService} — a single source future readers are pointed back to, not two
 * call sites that can quietly drift apart.
 *
 * Keyed on the REAL 9-value {@code shipment_internal_state} enum (created, with_courier,
 * delivered, returning, returned, lost, exception, terminated, cancelled) — confirmed
 * against V1__baseline.sql and the §8.3 seed (V2__bosta_seed.sql). There is no
 * in_transit/out_for_delivery/preparing/return_in_transit value; Bosta's granular codes
 * collapse into this set before they ever reach {@code internal_state}, so the ladder
 * below is deliberately coarser than the raw Bosta vocabulary.
 *
 * Pure function: every input is a primitive already fetched by the caller (no DB access
 * here). {@code maxProgressRank} in particular MUST be computed the same way by every
 * caller — see {@link #maxProgressRank} for the Java-side reducer used by the detail path,
 * and the mirrored SQL CASE in {@code OrderController.list()}'s LATERAL for the list path.
 * {@code OrderStatusListDetailParityTest} asserts the two never disagree.
 */
public final class OrderStatusDeriver {

    private OrderStatusDeriver() {}

    /**
     * Cancel pending (ClickUp 123ru7v3m7g, 2026-11-30) — THE rule for "cancelled, still to be unpacked": a cancel was
     * flagged ({@code cancel_requested_at}, FulfillService.cancelOrder — Traced's Cancel or Shopify's orders/cancelled)
     * on an order whose packed pieces are still in the warehouse, so its status is still packed / awaiting_pickup /
     * self_pickup_pending until the unpack sets it 'cancelled'. Every reader that asks "is this order cancelled" (the
     * Orders badge and Cancelled tab, analytics and finances) treats it as cancelled from the moment it is flagged.
     * {@code o} = an orders / merchant_orders / warehouse_orders alias; never NULL.
     */
    public static String cancelPendingSql(String o) {
        return " (" + o + ".cancel_requested_at IS NOT NULL AND " + o + ".status IN ('packed'::order_status, "
            + "'awaiting_pickup'::order_status, 'self_pickup_pending'::order_status)) ";
    }

    /** The status {@link #derive} is given: 'cancelled' while a cancel is pending ({@link #cancelPendingSql}). */
    public static String statusForDerive(String orderStatus, boolean cancelPending) {
        return cancelPending ? "cancelled" : orderStatus;
    }

    /**
     * Deleted-in-Bosta slice 4: the forward legs that feed {@link #derive} and the shipping badge — a leg
     * confirmed deleted in Bosta ({@code provider_deleted_at}) is "no shipment" there, so the order shows its
     * own status and the badge "Awaiting booking" until a new delivery links. Appended (unqualified columns)
     * to every input query's latest-forward-leg subquery; the derivation itself is unchanged.
     */
    public static final String LIVE_FORWARD_LEG_SQL = " AND provider_deleted_at IS NULL ";

    public enum Tone { NEUTRAL, INFO, SUCCESS, WARN, DANGER }

    public record Chip(String key, Tone tone, Integer count) {
        public static Chip of(String key, Tone tone) { return new Chip(key, tone, null); }
    }

    public record HistoricalNote(String key, int count) {}

    public record DerivedOrderStatus(
        String primaryKey,
        Tone tone,
        List<Chip> healthChips,
        HistoricalNote historicalNote,
        String conflictKey,
        boolean notTraced,
        // Slice 1 (status-split fix) — purely additive, does not affect primaryKey/tone/chips/
        // conflictKey/notTraced in any way. `shipmentInternalState` reaching a rank (progress_rank
        // 1, i.e. 'created'/label_created) is NOT proof packing happened — Mode-B webhook
        // auto-match (ShipmentLinkService.tryMatchDelivery(), unguarded) can create that shipment
        // row while the order is still pre-pack. packedConfirmed is true only when either Traced's
        // own order.status independently confirms packing, or the shipment has progressed far
        // enough (courier physically holding it, or a non-cancelled terminal state) that packing
        // is physically unavoidable. See PROGRESS.md "Orders — status-split fix" for the full
        // diagnosis. Consumed by funnel()/summary() to stop miscounting never-packed orders as
        // "past packing" (Courier/With courier); the frontend stepper computes its own equivalent
        // signal independently from already-fetched OrderDetail fields, not from this field.
        boolean packedConfirmed,
        // Orders-rebuild pass (a) — additive fulfillment facet, computed from fields this method
        // already derives (packedConfirmed, primaryKey, tone). primaryKey/tone remain the
        // delivery/composite facet exactly as before — untouched by this addition, still the
        // sole input to funnel()/summary()/the stepper/OrderStatusListDetailParityTest. Frontend
        // renders both facets straight through i18n with no client-side re-derivation.
        String fulfillmentKey,
        Tone fulfillmentTone
    ) {}

    // ── progress_rank ladder ─────────────────────────────────────────────────
    // Only the 3 non-terminal, non-exception internal_state values carry a rank.
    // 'exception' contributes 0 (never wins maxRank over real progress).
    // Terminal states are handled by the `terminal` branch directly, not via rank.
    public static final Map<String, Integer> PROGRESS_RANK = Map.of(
        "created",      1,
        "with_courier", 2,
        "returning",    3,
        "exception",    0
    );

    public static final Set<String> TERMINAL_STATES =
        Set.of("delivered", "returned", "lost", "terminated", "cancelled");

    // ── A3: cancelled-order conflict states ─────────────────────────────────
    // A cancelled order's shipment reaching one of these is "clean" — no conflict.
    // Everything else (delivered, or still live) is a merchant-visible problem.
    private static final Set<String> CONFLICT_LIVE_STATES =
        Set.of("created", "with_courier", "returning", "exception");

    /**
     * Java-side reducer for the detail path: MAX(progress_rank) over the shipment's
     * fetched history states, falling back to the shipment's OWN current internal_state
     * when history is empty. That fallback is not defensive filler — V40's migration
     * note is explicit that pre-V40 shipments have zero history rows and the current
     * internal_state is the sole source of truth for those until a new transition
     * arrives, so a naive MAX-over-history-only would silently rank every legacy
     * shipment at 0.
     */
    public static Integer maxProgressRank(List<String> historyStates, String currentInternalState) {
        Integer max = null;
        for (String s : historyStates) {
            Integer rank = PROGRESS_RANK.get(s);
            if (rank != null && (max == null || rank > max)) max = rank;
        }
        if (max == null) max = PROGRESS_RANK.get(currentInternalState);
        return max;
    }

    // ── pipeline (no shipment) labels — full 13-value order_status map ─────────
    private static final Map<String, String> PIPELINE_KEY = Map.ofEntries(
        Map.entry("new",                  "status.new"),
        Map.entry("confirmed",            "status.confirmed"),
        Map.entry("ready_to_pick",        "status.ready_to_pick"),
        Map.entry("picking",              "status.picking"),
        Map.entry("packed",               "status.packed"),
        Map.entry("awaiting_pickup",      "status.awaiting_courier"),
        Map.entry("with_courier",         "status.in_transit"),
        Map.entry("delivered",            "status.delivered"),
        Map.entry("returning",            "status.returning"),
        Map.entry("returned",             "status.returned"),
        Map.entry("lost",                 "status.lost"),
        Map.entry("cancelled",            "status.cancelled"),
        Map.entry("self_pickup_pending",  "status.self_pickup_pending")
    );

    private static final Map<String, Tone> PIPELINE_TONE = Map.ofEntries(
        Map.entry("new",                  Tone.NEUTRAL),
        Map.entry("confirmed",            Tone.NEUTRAL),
        Map.entry("ready_to_pick",        Tone.INFO),
        Map.entry("picking",              Tone.INFO),
        Map.entry("packed",               Tone.INFO),
        Map.entry("awaiting_pickup",      Tone.INFO),
        Map.entry("with_courier",         Tone.INFO),
        Map.entry("delivered",            Tone.SUCCESS),
        Map.entry("returning",            Tone.WARN),
        Map.entry("returned",             Tone.WARN),
        Map.entry("lost",                 Tone.DANGER),
        Map.entry("cancelled",            Tone.NEUTRAL),
        Map.entry("self_pickup_pending",  Tone.INFO)
    );

    // ── shipment-linked terminal labels ─────────────────────────────────────
    private static final Map<String, String> TERMINAL_KEY = Map.of(
        "delivered",  "status.delivered",
        "returned",   "status.returned",
        "lost",       "status.lost",
        "terminated", "status.terminated",
        "cancelled",  "status.cancelled"
    );

    private static final Map<String, Tone> TERMINAL_TONE = Map.of(
        "delivered",  Tone.SUCCESS,
        "returned",   Tone.WARN,
        "lost",       Tone.DANGER,
        "terminated", Tone.DANGER,
        // Shipment-side 'cancelled' (Bosta code 49/104) while order.status is NOT
        // cancelled is abnormal — Bosta dropped the parcel without Traced knowing —
        // so it gets a warier tone than the deliberate order.status==cancelled branch.
        "cancelled",  Tone.WARN
    );

    // ── furthest-progress (non-terminal, shipment-linked) labels ───────────
    // rank 1 == internal_state 'created' — labeled "Label created" (not "Awaiting
    // courier", which stays reserved for the pipeline's own awaiting_pickup stage below;
    // conflating the two read as the same event when they are not).
    private static final Map<Integer, String> PROGRESS_KEY = Map.of(
        1, "status.label_created",
        2, "status.in_transit",
        3, "status.returning"
    );

    private static final Map<Integer, Tone> PROGRESS_TONE = Map.of(
        1, Tone.INFO,
        2, Tone.INFO,
        3, Tone.WARN
    );

    // ── §8.4 NDR exception_code → chip map ──────────────────────────────────
    // Only codes 1/3/8 (+ their return-side "postponed" synonyms 21/22) have
    // dedicated A5 copy today. Every other seeded NDR code (V2__bosta_seed.sql)
    // falls back to a generic chip, DANGER-toned for the 5 courier-side-evidence
    // codes (26-30: damaged/empty/incomplete/doesn't-belong/opened) and WARN for
    // the rest. This is a deliberate simplification, not full 1:1 §8.4 coverage —
    // flagged for review rather than inventing ~15 more copy keys unasked.
    private static final Map<Integer, String> NDR_CHIP_KEY = Map.of(
        1,  "chip.not_at_address",
        3,  "chip.postponed",
        8,  "chip.customer_refused",
        21, "chip.postponed",
        22, "chip.postponed"
    );

    private static final Set<Integer> NDR_CRITICAL_CODES = Set.of(26, 27, 28, 29, 30);

    // ── A3.1: leg-scoped shipment status (no order-level precedence) ───────────
    // For a SINGLE shipment leg's own current internal_state — used by the return-leg
    // ShipmentCard, which has no order.status/cancelled/conflict concept of its own (that's
    // order-scoped, decided by derive() for the forward leg only). Deliberately NOT reused
    // for the forward leg — the header owns forward status; adding this here too would
    // recreate the exact two-pills contradiction A1 was built to kill.
    //
    // Values mirror derive()'s per-state branches one-for-one (terminal labels = TERMINAL_KEY/
    // TERMINAL_TONE; created/with_courier/returning = PROGRESS_KEY/PROGRESS_TONE at that
    // state's own rank; exception = the same "status.needs_attention"/WARN derive() uses) —
    // OrderStatusDeriverTest asserts leg status never disagrees with what derive() would
    // produce for an equivalent non-cancelled, no-failed-attempts, unregressed shipment.
    private static final Map<String, String> LEG_KEY = Map.of(
        "created",      "status.label_created",
        "with_courier", "status.in_transit",
        "returning",    "status.returning",
        "exception",    "status.needs_attention",
        "delivered",    "status.delivered",
        "returned",     "status.returned",
        "lost",         "status.lost",
        "terminated",   "status.terminated",
        "cancelled",    "status.cancelled"
    );

    private static final Map<String, Tone> LEG_TONE = Map.of(
        "created",      Tone.INFO,
        "with_courier", Tone.INFO,
        "returning",    Tone.WARN,
        "exception",    Tone.WARN,
        "delivered",    Tone.SUCCESS,
        "returned",     Tone.WARN,
        "lost",         Tone.DANGER,
        "terminated",   Tone.DANGER,
        "cancelled",    Tone.WARN
    );

    public record LegStatus(String primaryKey, Tone tone) {}

    /**
     * A3.1 — leg-scoped badge for a shipment leg's own internal_state. No order-level
     * precedence (no cancelled/conflict/pipeline branches, no health chips, no historical
     * notes) — those concepts belong to the order-level headline computed by {@link #derive}.
     */
    public static LegStatus deriveLegStatus(String internalState) {
        String key  = LEG_KEY.getOrDefault(internalState, "status.awaiting_courier");
        Tone   tone = LEG_TONE.getOrDefault(internalState, Tone.INFO);
        return new LegStatus(key, tone);
    }

    /**
     * V169 — a generic (non-Bosta courier) leg: same ladder, but with_courier reads "With {carrier}"
     * ({@link #WITH_CARRIER_KEY}) — Traced has no tracking for it, so never "In transit". Any other
     * provider gives exactly {@link #deriveLegStatus(String)}.
     */
    public static LegStatus deriveLegStatus(String internalState, String provider) {
        LegStatus s = deriveLegStatus(internalState);
        if (GENERIC.equals(provider) && "with_courier".equals(internalState)) return new LegStatus(WITH_CARRIER_KEY, s.tone());
        if (GENERIC.equals(provider) && "delivered".equals(internalState)) return new LegStatus(DELIVERED_WITH_CARRIER_KEY, s.tone());
        return s;
    }

    /** V169: "With {{carrier}}" — the carrier name comes from the order's shipping badge / the shipment. */
    public static final String WITH_CARRIER_KEY = "status.with_carrier";
    /** G3: "Delivered · {{carrier}}" — a generic leg delivered (Shopify's status, or Mark delivered). */
    public static final String DELIVERED_WITH_CARRIER_KEY = "status.delivered_with_carrier";
    private static final String GENERIC = "generic";

    // ── the derivation ───────────────────────────────────────────────────────

    public static DerivedOrderStatus derive(
            String orderStatus,
            String shipmentInternalState,   // null = no forward shipment linked
            Integer maxProgressRank,
            int numberOfAttempts,
            int failedDeliveryAttempts,
            Integer exceptionCode,
            Boolean isDelayed,
            Boolean slaBreached,
            boolean notTraced) {
        return derive(orderStatus, shipmentInternalState, maxProgressRank, numberOfAttempts, failedDeliveryAttempts,
            exceptionCode, isDelayed, slaBreached, notTraced, null);
    }

    /**
     * V169: as above, plus the forward shipment's provider. A generic (non-Bosta courier) leg uses the
     * same furthest-progress rule; only its with_courier rung reads {@link #WITH_CARRIER_KEY} instead of
     * "In transit". 'bosta' or null gives exactly the 9-argument result.
     */
    public static DerivedOrderStatus derive(
            String orderStatus,
            String shipmentInternalState,
            Integer maxProgressRank,
            int numberOfAttempts,
            int failedDeliveryAttempts,
            Integer exceptionCode,
            Boolean isDelayed,
            Boolean slaBreached,
            boolean notTraced,
            String forwardProvider) {

        boolean shipmentLinked = shipmentInternalState != null;
        boolean terminal = shipmentLinked && TERMINAL_STATES.contains(shipmentInternalState);
        boolean orderCancelled = "cancelled".equals(orderStatus);

        String primaryKey;
        Tone tone;

        if (orderCancelled) {
            // The conflict flag (below) carries the risk signal; the primary label stays
            // the deliberate merchant decision, not a shipment waypoint (design rule 4).
            primaryKey = "status.cancelled";
            tone = Tone.NEUTRAL;
        } else if (shipmentLinked) {
            if (terminal) {
                primaryKey = TERMINAL_KEY.get(shipmentInternalState);
                tone = TERMINAL_TONE.get(shipmentInternalState);
                // G3: a generic leg's delivered reads "Delivered · {carrier}" (same tone).
                if (GENERIC.equals(forwardProvider) && "delivered".equals(shipmentInternalState)) primaryKey = DELIVERED_WITH_CARRIER_KEY;
            } else if (failedDeliveryAttempts >= 1) {
                primaryKey = "status.delivery_failed";
                tone = Tone.WARN;
            } else if ("exception".equals(shipmentInternalState)) {
                primaryKey = "status.needs_attention";
                tone = Tone.WARN;
            } else {
                int rank = maxProgressRank != null ? maxProgressRank : 1;
                primaryKey = PROGRESS_KEY.getOrDefault(rank, "status.awaiting_courier");
                tone = PROGRESS_TONE.getOrDefault(rank, Tone.INFO);
                if (rank == 2 && GENERIC.equals(forwardProvider)) primaryKey = WITH_CARRIER_KEY;
            }
        } else {
            primaryKey = PIPELINE_KEY.getOrDefault(orderStatus, "status.new");
            tone = PIPELINE_TONE.getOrDefault(orderStatus, Tone.NEUTRAL);
        }

        List<Chip> chips = new ArrayList<>();
        HistoricalNote note = null;

        // A3: a cancelled order shows the conflict flag as its sole overlay — health
        // chips (delayed/failed/NDR) are suppressed so "Cancelled" isn't cluttered with
        // signals that belong to a shipment the merchant has already decided to kill.
        if (shipmentLinked && !terminal && !orderCancelled) {
            if (failedDeliveryAttempts >= 1) {
                chips.add(new Chip("chip.failed_attempts", Tone.DANGER, failedDeliveryAttempts));
            }
            if (exceptionCode != null) {
                String chipKey = NDR_CHIP_KEY.get(exceptionCode);
                Tone chipTone = NDR_CRITICAL_CODES.contains(exceptionCode) ? Tone.DANGER : Tone.WARN;
                chips.add(Chip.of(chipKey != null ? chipKey : "chip.exception", chipTone));
            }
            if (Boolean.TRUE.equals(isDelayed) || Boolean.TRUE.equals(slaBreached)) {
                chips.add(Chip.of("chip.delayed", Tone.WARN));
            }
        } else if (shipmentLinked && terminal) {
            if ("delivered".equals(shipmentInternalState) && numberOfAttempts > 1) {
                note = new HistoricalNote("note.delivered_attempt", numberOfAttempts);
            } else if ("returned".equals(shipmentInternalState) && failedDeliveryAttempts >= 1) {
                note = new HistoricalNote("note.returned_after", failedDeliveryAttempts);
            }
        }

        String conflictKey = computeConflictKey(orderCancelled, shipmentLinked, shipmentInternalState);

        // Slice 1 — see the record's own doc comment. Computed unconditionally, independent of
        // which primaryKey branch fired above, from inputs this method already receives — no new
        // parameters, no new SQL columns, no migration.
        boolean packedConfirmed =
               PACKED_OR_LATER_STATUSES.contains(orderStatus)
            || (maxProgressRank != null && maxProgressRank >= 2)
            || (terminal && !"cancelled".equals(shipmentInternalState));

        // Fulfillment facet — orthogonal to the delivery/composite facet above (primaryKey/tone).
        // Cancelled and returned/returning read the SAME key+tone on both facets (a returned
        // order is unfulfilled AND its delivery leg is "returned" — expected overlap, not a bug;
        // cancelled mirrors the orderCancelled branch's existing suppression). Otherwise, once
        // packing is confirmed the merchant's fulfillment obligation is done regardless of how
        // the delivery leg is going (in transit, delivered, even a failed attempt or a lost/
        // terminated shipment) — "status.fulfilled" is the one new catalog key this needs
        // (approved). Pre-pack, reuse the same PIPELINE_KEY/PIPELINE_TONE the no-shipment branch
        // above already uses — no new map.
        String fulfillmentKey;
        Tone fulfillmentTone;
        boolean shipmentReturnLeg = shipmentLinked
            && ("returned".equals(shipmentInternalState) || "returning".equals(shipmentInternalState));
        if (orderCancelled || shipmentReturnLeg) {
            fulfillmentKey = primaryKey;
            fulfillmentTone = tone;
        } else if (packedConfirmed) {
            fulfillmentKey = "status.fulfilled";
            fulfillmentTone = Tone.SUCCESS;
        } else {
            fulfillmentKey = PIPELINE_KEY.getOrDefault(orderStatus, "status.new");
            fulfillmentTone = PIPELINE_TONE.getOrDefault(orderStatus, Tone.NEUTRAL);
        }

        return new DerivedOrderStatus(
            primaryKey, tone, chips, note, conflictKey, notTraced, packedConfirmed,
            fulfillmentKey, fulfillmentTone);
    }

    // packed/awaiting_pickup/with_courier/delivered — order.status values that can only be
    // reached after FulfillService.complete()'s scan-gated pack event has fired.
    private static final Set<String> PACKED_OR_LATER_STATUSES =
        Set.of("packed", "awaiting_pickup", "with_courier", "delivered");

    /**
     * A3 — cancelled orders only. Read-only display signal; does not create an exception
     * (Part B) and does not touch cancelOrder. delivered -> distinct "but delivered" key
     * (different remediation: reconcile COD / arrange a return) from a still-live shipment
     * (remediation: cancel the AWB at Bosta before the courier collects). Everything else
     * (returned/terminated/cancelled/lost, or no shipment at all) is a clean cancel — null.
     */
    private static String computeConflictKey(boolean orderCancelled, boolean shipmentLinked,
                                              String shipmentInternalState) {
        if (!orderCancelled || !shipmentLinked) return null;
        if ("delivered".equals(shipmentInternalState)) return "status.conflict.cancelled_but_delivered";
        if (CONFLICT_LIVE_STATES.contains(shipmentInternalState)) return "status.conflict.live_shipment";
        return null;
    }

    /**
     * "Not yet packed" = the funnel's New + Picking buckets (OrderController.funnel(), the embedded funnel and
     * OverviewService.lateToPack all agree on it). A shipment record existing (status.awaiting_courier /
     * status.label_created) is not proof packing happened: when packedConfirmed is false the order is still
     * pre-pack whatever rank the shipment reached. (Moved here from OverviewService.isStillPrePack, V139.)
     */
    public static boolean isPrePack(String orderStatus, DerivedOrderStatus derived) {
        String primaryKey = derived.primaryKey();
        boolean isCourierAwbState =
            "status.awaiting_courier".equals(primaryKey) || "status.label_created".equals(primaryKey);
        if (isCourierAwbState && !derived.packedConfirmed()) return true;
        return switch (primaryKey) {
            case "status.new", "status.confirmed", "status.ready_to_pick", "status.picking" -> true;
            default -> false;
        };
    }
}
