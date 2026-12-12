package com.traceability.portal;

import java.util.Map;
import java.util.regex.Pattern;

/**
 * Shopify-native returns S5a / S5b — the shared rules of "Traced creates the matching Return in Shopify".
 *
 * <p>{@link #tracedCreatedSql}: THE rule for "this mirrored Shopify return was created by Traced" — its GID is a
 * request's {@code shopify_return_gid}, or one of its lines carries a request's marker ("Traced RR-XXXXXX" in the
 * return reason note; covers a create whose answer never reached Traced). Such a return is never treated as
 * Shopify-native: no S3b shadow, no S4 expected-back line / intake alerts, not an S2 duplicate, not a Returns list
 * case S. It still counts in {@code shopify_restocked_units} — a merchant restocking it by hand in Shopify must still
 * be caught by the S1b guard.
 */
public final class ShopifyReturnSyncRules {

    private ShopifyReturnSyncRules() {}

    /** The marker Traced puts in every return line note it creates: "Traced " + the request reference. */
    public static String marker(String reference) {
        return "Traced " + reference;
    }

    /** A note carrying any request marker (SQL regex, POSIX). */
    static final String MARKER_REGEX = "Traced RR-[A-Z0-9]{6}";
    static final Pattern MARKER = Pattern.compile("Traced (RR-[A-Z0-9]{6})");

    /**
     * True when the shopify_returns row aliased {@code r} was created by Traced. Binds nothing; needs {@code r} in
     * scope (tenant_id, return_gid, id).
     */
    public static String tracedCreatedSql(String r) {
        return "(EXISTS (SELECT 1 FROM return_requests tcq WHERE tcq.tenant_id = " + r + ".tenant_id " +
               "          AND tcq.shopify_return_gid = " + r + ".return_gid) " +
               " OR EXISTS (SELECT 1 FROM shopify_return_lines tcl WHERE tcl.return_id = " + r + ".id " +
               "          AND tcl.tenant_id = " + r + ".tenant_id AND tcl.reason_note ~ '" + MARKER_REGEX + "'))";
    }

    /**
     * The request types that get a Shopify return: refunds (S5a) and exchanges (S5b, option A, approved 2026-11-08) —
     * an exchange goes to Shopify as a RETURN ONLY (the item coming back), never with an exchange line: the
     * replacement is Traced's own internal order and its stock leaves through Step 5a's −1.
     */
    public static final java.util.Set<String> SYNCED_TYPES = java.util.Set.of("refund", "exchange");

    /** SQL list of {@link #SYNCED_TYPES}. */
    static final String SYNCED_TYPES_SQL = "('refund', 'exchange')";

    /** Shopify's limit on a return line's returnReasonNote. */
    public static final int NOTE_LIMIT = 255;

    /** The last part of an exchange line note (2026-04's ReturnInput has no return-level note to carry it). */
    static final String EXCHANGE_WARNING = "Exchanged via Traced — don't refund in Shopify";

    /**
     * S5b — the line note of an exchange's Shopify return: "Traced RR-XXXXXX · exchanged for <product / variant>",
     * then "collect EGP X via Bosta" (or "via courier" for a store's own courier) when the frozen collect is &gt; 0,
     * then {@link #EXCHANGE_WARNING}. At most {@link #NOTE_LIMIT} characters (code points — never a split
     * character): the marker always stays whole, the warning is dropped first, then the product name is shortened
     * with "…"; the collect amount is never cut.
     */
    public static String exchangeNote(String reference, String replacementLabel, java.math.BigDecimal collect,
                                      boolean ownCourier) {
        return exchangeNote(reference, replacementLabel, collect, null, ownCourier);
    }

    /**
     * As above, with what the store owes the customer (the frozen {@code customer_owed} of a cheaper replacement):
     * "refund EGP X to customer" in place of the collect part. Only a positive amount is ever written — 0, none or
     * a negative value writes no money part at all (never "collect EGP 0", never a negative amount).
     */
    public static String exchangeNote(String reference, String replacementLabel, java.math.BigDecimal collect,
                                      java.math.BigDecimal owed, boolean ownCourier) {
        return exchangeNote(reference, replacementLabel, collect, owed, ownCourier, false);
    }

    /**
     * As above; V248: a defect replacement (the same item again) says "replacement (same item): {label}" in place of
     * "exchanged for {label}" — its line is the very variant it is replaced with. Same limits and cutting order.
     */
    public static String exchangeNote(String reference, String replacementLabel, java.math.BigDecimal collect,
                                      java.math.BigDecimal owed, boolean ownCourier, boolean replacement) {
        String marker = marker(reference);
        String sep = " · ";
        String cod = collect != null && collect.signum() > 0
            ? "collect EGP " + collect.stripTrailingZeros().toPlainString() + (ownCourier ? " via courier" : " via Bosta")
            : owed != null && owed.signum() > 0
                ? "refund EGP " + owed.stripTrailingZeros().toPlainString() + " to customer"
                : null;
        String product = replacement
            ? "replacement (same item)" + (replacementLabel == null || replacementLabel.isBlank() ? "" : ": " + replacementLabel.strip())
            : "exchanged for " + (replacementLabel == null || replacementLabel.isBlank()
                ? "another item" : replacementLabel.strip());
        String tail = cod == null ? "" : sep + cod;
        String full = marker + sep + product + tail + sep + EXCHANGE_WARNING;
        if (cps(full) <= NOTE_LIMIT) return full;
        String noWarning = marker + sep + product + tail;
        if (cps(noWarning) <= NOTE_LIMIT) return noWarning;
        int room = NOTE_LIMIT - cps(marker + sep) - cps(tail) - 1;   // 1 for "…"
        return marker + sep + (room > 0 ? firstCodePoints(product, room) : "") + "…" + tail;
    }

    /** {@code s} cut to at most {@code max} code points (never inside a surrogate pair); null stays null. */
    public static String truncate(String s, int max) {
        return s == null || cps(s) <= max ? s : firstCodePoints(s, max);
    }

    private static int cps(String s) {
        return s.codePointCount(0, s.length());
    }

    private static String firstCodePoints(String s, int n) {
        return s.substring(0, s.offsetByCodePoints(0, Math.min(n, cps(s))));
    }

    /**
     * Item states that keep a request's Shopify return from being closed / cancelled: still expected, or back but not
     * graded yet. Process always comes first; the end waits for it.
     */
    static final java.util.Set<String> END_PENDING_ITEM = java.util.Set.of("awaiting", "arrived");

    /** End blocker: an item is still expected, or back but not graded ({@link #END_PENDING_ITEM}). */
    public static final String BLOCKER_ITEM_PENDING = "item_pending";

    /** End blocker (R3): a refund recorded in Traced is still on its way to Shopify, or its answer is unconfirmed. */
    public static final String BLOCKER_REFUND_NOT_RECORDED = "refund_not_recorded";

    /**
     * R3 — the refund claim of one return_refunds row that isn't voided, as the end rule sees it: its action's status
     * and attempts, or a null status when no claim exists yet.
     */
    public record RefundClaim(String status, int attempts) {}

    /**
     * R2 (2026-12-06) — THE rule for "may this request's Shopify return be closed / cancelled now?": the reasons it
     * must wait, empty when nothing blocks. A blocked return is still PROCESSED unit by unit; only its end waits.
     *
     * <p>Every check is answered from what the caller passes; a check whose input is null is skipped (the pre-read
     * call passes no {@code ret}; the drawer passes no {@code ctx}). Later slices plug in here — never next to it:
     * <ul>
     *   <li>{@link #BLOCKER_ITEM_PENDING}: an item is still expected, or back but not graded.</li>
     *   <li>R3 {@link #BLOCKER_REFUND_NOT_RECORDED} (from {@code refunds}: one claim per refund row that isn't voided,
     *       only once the refund is due — {@link #refundDue}): blocks while a claim is missing, pending, failed with
     *       attempts left, or unconfirmed (failed_ambiguous — until the order's refunds are read for the marker, or a
     *       person settles it). Never blocks for a recorded (applied), skipped (card / mixed / not paid / no permission
     *       / more than is left to refund — "Record it yourself"), resolved ("I recorded it in Shopify"),
     *       needs_review, or a claim out of automatic attempts: those never hold the end forever. Shopify closes a
     *       fully processed return by itself anyway (R3 dev-store fact a), so in practice this shows in the drawer.</li>
     *   <li>R4 {@link ShopifyExchangeHoldRules#BLOCKER_EXCHANGE_FO_OPEN}: a hold row of the request is neither
     *       fulfilled nor undone (a refundCreate CANCEL) — Shopify's returnClose does NOT refuse while the exchange
     *       fulfillment order is held (R0 fact c), so this wait is the only guard. Read from Traced's hold rows (Shopify
     *       auto-closes a fully processed return, so the return's own state can't be the source).</li>
     * </ul>
     */
    static java.util.List<String> endBlockers(ShopifyReturnSyncService.Ctx ctx,
                                              java.util.List<ShopifyReturnSyncService.Item> items,
                                              com.fasterxml.jackson.databind.JsonNode ret) {
        return endBlockers(ctx, items, ret, null);
    }

    static java.util.List<String> endBlockers(ShopifyReturnSyncService.Ctx ctx,
                                              java.util.List<ShopifyReturnSyncService.Item> items,
                                              com.fasterxml.jackson.databind.JsonNode ret,
                                              java.util.List<RefundClaim> refunds) {
        return endBlockers(ctx, items, ret, refunds, false);
    }

    /** {@code exchangeFoOpen}: {@link ShopifyExchangeHoldRules#hasOpenHold} for the request (R4). */
    static java.util.List<String> endBlockers(ShopifyReturnSyncService.Ctx ctx,
                                              java.util.List<ShopifyReturnSyncService.Item> items,
                                              com.fasterxml.jackson.databind.JsonNode ret,
                                              java.util.List<RefundClaim> refunds,
                                              boolean exchangeFoOpen) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (items != null && items.stream().anyMatch(i -> END_PENDING_ITEM.contains(i.itemStatus()))) {
            out.add(BLOCKER_ITEM_PENDING);
        }
        if (refunds != null && refunds.stream().anyMatch(ShopifyReturnSyncRules::refundInMotion)) {
            out.add(BLOCKER_REFUND_NOT_RECORDED);
        }
        if (exchangeFoOpen) out.add(ShopifyExchangeHoldRules.BLOCKER_EXCHANGE_FO_OPEN);
        return out;
    }

    /** A refund claim still on its way (or unconfirmed): what {@link #BLOCKER_REFUND_NOT_RECORDED} waits for. */
    static boolean refundInMotion(RefundClaim c) {
        String s = c.status();
        return s == null || "pending".equals(s) || "failed_ambiguous".equals(s)
            || ("failed".equals(s) && c.attempts() < MAX_ATTEMPTS);
    }

    /**
     * R3 — the request's refunds are due in Shopify: a refund request once it is 'refunded', an exchange (owed money,
     * a cheaper replacement) once it is 'exchanged'. Before that nothing is sent (a refund can still be voided).
     */
    static boolean refundDue(String type, String status) {
        return ("refund".equals(type) && "refunded".equals(status))
            || ("exchange".equals(type) && "exchanged".equals(status));
    }

    /**
     * R3 — the note on the Shopify refund: "Refunded outside Shopify via Traced RR-XXXXXX · ref 1a2b3c4d" (the first
     * 8 hex digits of the return_refunds id). The tail makes each row's refund findable on its own after an unconfirmed
     * answer (a request can carry several refund rows); {@link #refundMarker} is what the read-back looks for.
     */
    public static String refundNote(String reference, java.util.UUID refundId) {
        return "Refunded outside Shopify via Traced " + reference + " · " + refundMarker(refundId);
    }

    /** The part of {@link #refundNote} unique to one return_refunds row. */
    public static String refundMarker(java.util.UUID refundId) {
        return "ref " + refundId.toString().substring(0, 8);
    }

    /** R3 — the @idempotent key of one return_refunds row's refund record. */
    public static String refundKey(java.util.UUID refundId) {
        return "traced-refund-" + refundId;
    }

    /** R3 — what to do with one refund row, from a fresh read of the order's payments. */
    public record RefundPlan(String skipReason, String parentGid, String gateway) {
        static RefundPlan skip(String reason) { return new RefundPlan(reason, null, null); }
        public boolean send() { return skipReason == null; }
    }

    /** Skip: a payment that isn't manual (card, gift card, store credit — or a mix with manual). */
    public static final String SKIP_NOT_MANUAL = "not_manual_payment";
    /** Skip: no successful payment (COD not marked paid — Shopify answers "Transaction cannot be refunded"). */
    public static final String SKIP_NOT_PAID = "not_paid";
    /** Skip: no manual payment has this much left to refund. */
    public static final String SKIP_OVER_REFUNDABLE = "over_refundable";

    static final java.util.Set<String> PAYMENT_KINDS = java.util.Set.of("SALE", "CAPTURE", "AUTHORIZATION");
    static final java.util.Set<String> PARENT_KINDS = java.util.Set.of("SALE", "CAPTURE");

    /**
     * R3 — THE payment rule for recording a refund in Shopify, from the order's transactions read fresh before every
     * call ({@code left} is updated by the caller after each refund it sent in the same run):
     * <ol>
     *   <li>No successful SALE / CAPTURE / AUTHORIZATION → {@link #SKIP_NOT_PAID}.</li>
     *   <li>Any successful one that isn't a manual gateway, or a gift card / store credit → {@link #SKIP_NOT_MANUAL}
     *       (card-paid and mixed orders are never recorded).</li>
     *   <li>The parent is the first successful manual SALE / CAPTURE whose amount, minus the successful REFUNDs
     *       already on it, covers {@code amount} — with that parent's own gateway. Shopify gives no
     *       maximumRefundable for manual gateways (null, R3 fact h), so Traced computes it. None → {@link #SKIP_OVER_REFUNDABLE}.</li>
     * </ol>
     */
    public static RefundPlan refundPlan(java.util.List<com.traceability.integrations.shopify.ShopifyReturnsWriteGateway.PaymentTx> txs,
                                        java.util.Map<String, java.math.BigDecimal> extraRefunded,
                                        java.math.BigDecimal amount) {
        java.util.List<com.traceability.integrations.shopify.ShopifyReturnsWriteGateway.PaymentTx> paid = txs.stream()
            .filter(t -> "SUCCESS".equals(t.status()) && PAYMENT_KINDS.contains(t.kind())).toList();
        if (paid.isEmpty()) return RefundPlan.skip(SKIP_NOT_PAID);
        for (var t : paid) {
            String g = t.gateway() == null ? "" : t.gateway().toLowerCase(java.util.Locale.ROOT);
            if (!t.manual() || g.contains("gift_card") || g.contains("store_credit")) return RefundPlan.skip(SKIP_NOT_MANUAL);
        }
        for (var p : paid) {
            if (!PARENT_KINDS.contains(p.kind())) continue;
            java.math.BigDecimal left = p.amount();
            for (var r : txs) {
                if ("REFUND".equals(r.kind()) && "SUCCESS".equals(r.status()) && p.id().equals(r.parentId())) {
                    left = left.subtract(r.amount());
                }
            }
            if (extraRefunded != null) left = left.subtract(extraRefunded.getOrDefault(p.id(), java.math.BigDecimal.ZERO));
            if (left.compareTo(amount) >= 0) return new RefundPlan(null, p.id(), p.gateway());
        }
        return RefundPlan.skip(SKIP_OVER_REFUNDABLE);
    }

    /** An end action (close / cancel) waiting for a person: unconfirmed, refused, or out of automatic attempts. */
    static boolean endStuck(String status, int attempts) {
        return "failed_ambiguous".equals(status) || "needs_review".equals(status)
            || ("failed".equals(status) && attempts >= MAX_ATTEMPTS);
    }

    /** SQL twin of {@link #endStuck} for the shopify_return_actions row aliased {@code a}. */
    static String endStuckSql(String a) {
        return "(" + a + ".action IN ('close', 'cancel') AND (" + a + ".status IN ('failed_ambiguous', 'needs_review') " +
               " OR (" + a + ".status = 'failed' AND " + a + ".attempts >= " + MAX_ATTEMPTS + ")))";
    }

    /** Request statuses after which nothing more happens on the Traced side (refunded / closed / exchanged). */
    static final java.util.Set<String> TERMINAL = java.util.Set.of("refunded", "closed", "exchanged");

    /** At most this many attempts for a write that failed DEFINITELY (nothing applied). */
    public static final int MAX_ATTEMPTS = 5;

    /** A claim still 'pending' after this long had no recorded answer → failed_ambiguous. */
    static final int STUCK_PENDING_MINUTES = 15;

    /** The Traced reason label sent in the line note (English; never the customer's own text). */
    static final Map<String, String> REASON_LABELS = Map.of(
        "wrong_size", "Wrong size",
        "damaged", "Damaged",
        "not_as_pictured", "Not as pictured",
        "wrong_item", "Wrong item",
        "changed_mind", "Changed mind",
        "other", "Other");
}
