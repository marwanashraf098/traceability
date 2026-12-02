package com.traceability.billing.renewal;

import com.traceability.billing.kashier.KashierClient;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Kashier S5 — THE classification of a renewal charge's result (approved 2026-12-02, answer 2). One table, used by the
 * response path and the reconciler alike:
 *
 * <table>
 *   <tr><th>Kashier said</th><th>Class</th><th>Attempt / subscription</th></tr>
 *   <tr><td>SUCCEEDED (2xx, SUCCESS, CAPTURED, 00)</td><td>CAPTURED</td><td>confirmed by the exact-reference lookup,
 *       then succeeded / period paid / subscription advanced</td></tr>
 *   <tr><td>AMBIGUOUS (timeout, 5xx, unreadable, PENDING / UNKNOWN …, already_paid) or an unexpected exception</td>
 *       <td>AMBIGUOUS</td><td>failed_ambiguous — NEVER re-sent; the reconciler looks the reference up</td></tr>
 *   <tr><td>NOT_SENT (the connection was never made)</td><td>NOT_SENT</td><td>failed 'not_sent', subscription
 *       untouched; the next daily run tries again with a NEW reference (3 in a row → needs_review)</td></tr>
 *   <tr><td>DECLINED with code {@code invalid_card} ("Invalid Card Details": the saved token is deleted, never stored
 *       or the card can't be used)</td><td>CARD_DECLINED</td><td>declined, subscription past_due</td></tr>
 *   <tr><td>DECLINED / order FAILED with an issuer response code (ISO style: 2 characters, letters or digits, e.g.
 *       05, 51, 54, 68, 91 — never 00)</td><td>CARD_DECLINED</td><td>declined, subscription past_due</td></tr>
 *   <tr><td>DECLINED anything else: {@code not_authorized} (403, our hash), {@code amount_too_small},
 *       {@code agreement_incomplete}, {@code customer_required}, {@code INVALID_REQUEST}, {@code other}, no code</td>
 *       <td>REJECTED (our side)</td><td>failed 'rejected' + operator alert, subscription untouched; the next daily
 *       run tries again with a NEW reference (3 in a row → needs_review)</td></tr>
 * </table>
 * Every class but CAPTURED and AMBIGUOUS means Kashier did not take money (no order, or an order that FAILED).
 */
public final class RenewalClassification {

    public enum Kind { CAPTURED, AMBIGUOUS, NOT_SENT, CARD_DECLINED, REJECTED }

    /** Codes that mean "this card can't be charged" even though Kashier created no order. */
    static final Set<String> CARD_PROBLEM_SLUGS = Set.of("invalid_card");

    /** An issuer response code: 2 characters (ISO 8583 style). "00" is approved and never a decline. */
    private static final Pattern ISSUER_CODE = Pattern.compile("[0-9A-Z]{2}");

    private RenewalClassification() {}

    public static Kind of(KashierClient.PaymentResult r) {
        if (r == null) return Kind.AMBIGUOUS;
        return switch (r.outcome()) {
            case SUCCEEDED -> Kind.CAPTURED;
            case AMBIGUOUS -> Kind.AMBIGUOUS;
            case NOT_SENT -> Kind.NOT_SENT;
            case DECLINED -> declined(r.code());
        };
    }

    /** A DECLINED response's code, or the code of a FAILED order's pay transaction (reconciler). */
    public static Kind declined(String code) {
        if (code == null) return Kind.REJECTED;
        String c = code.trim();
        if (CARD_PROBLEM_SLUGS.contains(c.toLowerCase(Locale.ROOT))) return Kind.CARD_DECLINED;
        if (ISSUER_CODE.matcher(c).matches() && !"00".equals(c)) return Kind.CARD_DECLINED;
        return Kind.REJECTED;
    }
}
