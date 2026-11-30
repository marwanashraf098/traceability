package com.traceability.inventory;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The Fulfill page search (S5, ClickUp 123ru7v3m7g, approved 2026-11-30) — ONE matcher for the three waybill-page
 * sections (Print batches today, Printed but not packed, Packed not picked up) and the queue page's Packed tab. Each
 * section keeps its own predicate and adds {@link #matchSql}; nothing is filtered over rows already loaded.
 *
 * What the box accepts, through the existing scan normalization only (no new path):
 * <ul>
 *   <li>an order number — "#3290" or "3290": exact first, then prefix ({@link #rankSql}). Invisible characters and
 *       whitespace are stripped and Arabic-Indic / Persian digits folded ({@link ScanInputNormalizer});</li>
 *   <li>a waybill — {@link TrackingNumberNormalizer#normalize}: a raw Bosta label "N-07-4412676272", the bare number,
 *       the QR's "BOSTA_…", spaced or Arabic-Indic digits. Any forward / return leg of the order with that tracking
 *       number matches; a generic courier's non-numeric number matches as typed (stripped).</li>
 * </ul>
 * Matching is exact on tracking numbers (never a prefix: a 10-digit waybill is not searched by its first digits).
 */
public final class FulfillSearch {

    private final String exact;        // order number without '#'
    private final String exactHash;    // with '#'
    private final String prefix;       // LIKE pattern, no '#'
    private final String prefixHash;   // LIKE pattern, with '#'
    private final List<String> trackings;

    private FulfillSearch(String digits, List<String> trackings) {
        this.exact = digits;
        this.exactHash = "#" + digits;
        String esc = digits.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
        this.prefix = esc + "%";
        this.prefixHash = "#" + esc + "%";
        this.trackings = trackings;
    }

    /** null when the box is empty (or only whitespace / a lone '#'): the section lists as it always did. */
    public static FulfillSearch parse(String raw) {
        if (raw == null) return null;
        String text = ScanInputNormalizer.foldDigits(ScanInputNormalizer.stripInvisible(raw));
        String digits = text.startsWith("#") ? text.substring(1) : text;
        if (digits.isEmpty()) return null;
        Set<String> tn = new LinkedHashSet<>();
        String normalized = TrackingNumberNormalizer.normalize(raw);
        if (normalized != null) tn.add(normalized);
        tn.add(text);
        return new FulfillSearch(digits, new ArrayList<>(tn));
    }

    /**
     * The order {@code o} (alias) matches: its number exactly or by prefix (with or without '#'), or one of its
     * shipments carries the waybill. Binds: {@link #matchBinds()}, in order.
     */
    public String matchSql(String o) {
        return "(" + o + ".number IN (?, ?) OR " + o + ".number LIKE ? ESCAPE '\\' OR " + o + ".number LIKE ? ESCAPE '\\' " +
               " OR EXISTS (SELECT 1 FROM shipments s_fs WHERE s_fs.order_id = " + o + ".id AND s_fs.tenant_id = " + o + ".tenant_id " +
               "            AND s_fs.tracking_number IN (" + String.join(", ", trackings.stream().map(t -> "?").toList()) + ")))";
    }

    public List<Object> matchBinds() {
        List<Object> b = new ArrayList<>(List.of(exact, exactHash, prefix, prefixHash));
        b.addAll(trackings);
        return b;
    }

    /** 0 = exact order number or the waybill, 1 = prefix — order {@code o}. Binds: {@link #rankBinds()}. */
    public String rankSql(String o) {
        return "(CASE WHEN " + o + ".number IN (?, ?) " +
               " OR EXISTS (SELECT 1 FROM shipments s_fr WHERE s_fr.order_id = " + o + ".id AND s_fr.tenant_id = " + o + ".tenant_id " +
               "            AND s_fr.tracking_number IN (" + String.join(", ", trackings.stream().map(t -> "?").toList()) + ")) " +
               " THEN 0 ELSE 1 END)";
    }

    public List<Object> rankBinds() {
        List<Object> b = new ArrayList<>(List.of(exact, exactHash));
        b.addAll(trackings);
        return b;
    }
}
