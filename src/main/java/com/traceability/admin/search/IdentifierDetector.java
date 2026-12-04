package com.traceability.admin.search;

import com.traceability.courier.GenericTrackingKey;
import com.traceability.integrations.shopify.ShopDomainNormalizer;
import com.traceability.inventory.ScanInputNormalizer;
import com.traceability.inventory.TrackingNumberNormalizer;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Super admin A2a — THE place a search box entry becomes identifiers (server-side only). Every interpretation that fits
 * is returned; the search runs each one through hatch #18 ({@code admin_resolve(kind, value)}, which only matches the
 * value exactly) and merges the results, tagging each match with the interpretation that found it. Normalisation uses
 * the existing normalisers — never a second definition:
 *
 * <table>
 *   <tr><th>kind</th><th>when</th><th>value sent</th></tr>
 *   <tr><td>uuid</td><td>a UUID</td><td>lowercase UUID — any primary key (tenant, order, shipment, request, exchange,
 *       user)</td></tr>
 *   <tr><td>email</td><td>contains @, one address</td><td>lowercase</td></tr>
 *   <tr><td>rr</td><td>RR-XXXXXX (dash optional, any case)</td><td>uppercase RR-XXXXXX</td></tr>
 *   <tr><td>shop_domain</td><td>{@link ShopDomainNormalizer} accepts it</td><td>handle.myshopify.com</td></tr>
 *   <tr><td>shopify_order</td><td>gid://shopify/Order/N, or 9–19 digits</td><td>gid://shopify/Order/N</td></tr>
 *   <tr><td>bosta_awb</td><td>{@link TrackingNumberNormalizer} gives 6–20 digits (hub prefix, BOSTA_ QR, spaces,
 *       Arabic digits)</td><td>digits</td></tr>
 *   <tr><td>generic_awb</td><td>{@link GenericTrackingKey} gives ≥ 6 chars with a digit</td><td>the key</td></tr>
 *   <tr><td>piece</td><td>{@link ScanInputNormalizer#normalizePiece} gives P+6 digits, PC-ULID or a ULID</td>
 *       <td>the normalised code</td></tr>
 *   <tr><td>phone</td><td>only digits and + - ( ) . spaces, 10–14 digits, an Egyptian mobile</td><td>V19 canonical:
 *       '0' + last 10 digits</td></tr>
 *   <tr><td>order_number</td><td>one token ≤ 30 chars of letters / digits / - with a digit, optional #</td><td>without
 *       the # (the hatch compares ltrim(number, '#'))</td></tr>
 *   <tr><td>tenant_name</td><td>has a letter, 2–100 chars, not an email / UUID / GID</td><td>LIKE-escaped text</td></tr>
 * </table>
 */
public final class IdentifierDetector {

    private IdentifierDetector() {}

    public static final int MAX_LENGTH = 200;

    public enum Kind {
        UUID("uuid", "Record id"),
        EMAIL("email", "Email"),
        RR("rr", "Return request"),
        SHOP_DOMAIN("shop_domain", "Shop domain"),
        SHOPIFY_ORDER("shopify_order", "Shopify order id"),
        BOSTA_AWB("bosta_awb", "Bosta AWB"),
        GENERIC_AWB("generic_awb", "Other courier AWB"),
        PIECE("piece", "Piece code"),
        PHONE("phone", "Customer phone"),
        ORDER_NUMBER("order_number", "Order number"),
        TENANT_NAME("tenant_name", "Merchant name");

        public final String wire;
        public final String label;

        Kind(String wire, String label) {
            this.wire = wire;
            this.label = label;
        }

        /** Phones and emails are personal data: never stored or echoed as typed. */
        public boolean personal() {
            return this == PHONE || this == EMAIL;
        }
    }

    public record Interpretation(Kind kind, String value) {}

    private static final Pattern UUID_RE =
            Pattern.compile("(?i)^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$");
    private static final Pattern EMAIL_RE = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
    private static final Pattern RR_RE = Pattern.compile("(?i)^RR-?([A-Z0-9]{6})$");
    private static final Pattern GID_RE = Pattern.compile("(?i)^gid://shopify/Order/([0-9]{1,19})$");
    private static final Pattern SHOPIFY_ID_RE = Pattern.compile("^[0-9]{9,19}$");
    private static final Pattern PIECE_RE = Pattern.compile("^(P[0-9]{6,}|PC-[0-9A-HJKMNP-TV-Z]{26}|[0-9A-HJKMNP-TV-Z]{26})$");
    private static final Pattern PHONE_CHARS = Pattern.compile("^[0-9+()\\-.]+$");
    private static final Pattern EG_MOBILE = Pattern.compile("^01[0125][0-9]{8}$");
    private static final Pattern ORDER_RE = Pattern.compile("^#?[A-Za-z0-9-]{1,30}$");
    private static final Pattern HAS_DIGIT = Pattern.compile("[0-9]");
    private static final Pattern HAS_LETTER = Pattern.compile("\\p{L}");
    private static final Pattern INVISIBLE_OR_SPACE = Pattern.compile("[\\p{Cf}\\p{Cc}\\p{Z}\\s]");

    /** Every interpretation that fits, in display order, without duplicates. Empty for blank input. */
    public static List<Interpretation> detect(String raw) {
        List<Interpretation> out = new ArrayList<>();
        if (raw == null) return out;
        String text = raw.strip();
        if (text.isEmpty() || text.length() > MAX_LENGTH) return out;
        String compact = ScanInputNormalizer.foldDigits(INVISIBLE_OR_SPACE.matcher(text).replaceAll(""));
        if (compact.isEmpty()) return out;

        if (UUID_RE.matcher(compact).matches()) {
            out.add(new Interpretation(Kind.UUID, compact.toLowerCase(Locale.ROOT)));
            return out;
        }
        if (compact.indexOf('@') >= 0) {
            if (EMAIL_RE.matcher(compact).matches()) {
                out.add(new Interpretation(Kind.EMAIL, compact.toLowerCase(Locale.ROOT)));
            }
            return out;
        }
        var rr = RR_RE.matcher(compact);
        if (rr.matches()) {
            out.add(new Interpretation(Kind.RR, "RR-" + rr.group(1).toUpperCase(Locale.ROOT)));
            return out;
        }
        var gid = GID_RE.matcher(compact);
        if (gid.matches()) {
            out.add(new Interpretation(Kind.SHOPIFY_ORDER, "gid://shopify/Order/" + gid.group(1)));
            return out;
        }
        try {
            out.add(new Interpretation(Kind.SHOP_DOMAIN, ShopDomainNormalizer.normalize(text).shopDomain()));
            return out;
        } catch (ShopDomainNormalizer.NotShopifyAddress ignored) {
            // not a shop address
        }

        String awb = TrackingNumberNormalizer.normalize(text);
        if (awb != null && awb.length() >= 6 && awb.length() <= 20) out.add(new Interpretation(Kind.BOSTA_AWB, awb));

        String phone = canonicalPhone(compact);
        if (phone != null) out.add(new Interpretation(Kind.PHONE, phone));

        String piece = ScanInputNormalizer.normalizePiece(text);
        if (piece != null && PIECE_RE.matcher(piece).matches()) out.add(new Interpretation(Kind.PIECE, piece));

        if (ORDER_RE.matcher(compact).matches() && HAS_DIGIT.matcher(compact).find()) {
            String n = compact.startsWith("#") ? compact.substring(1) : compact;
            if (!n.isEmpty()) out.add(new Interpretation(Kind.ORDER_NUMBER, n));
        }
        if (SHOPIFY_ID_RE.matcher(compact).matches()) {
            out.add(new Interpretation(Kind.SHOPIFY_ORDER, "gid://shopify/Order/" + compact));
        }

        String key = GenericTrackingKey.of(text);
        boolean punctuatedPhone = phone != null && !compact.chars().allMatch(Character::isDigit);
        if (!punctuatedPhone && key != null && key.length() >= 6 && key.length() <= 60 && HAS_DIGIT.matcher(key).find()) {
            out.add(new Interpretation(Kind.GENERIC_AWB, key));
        }

        if (HAS_LETTER.matcher(text).find() && text.length() >= 2 && text.length() <= 100) {
            out.add(new Interpretation(Kind.TENANT_NAME, likeEscape(text)));
        }
        return dedupe(out);
    }

    /**
     * The V19 canonical phone ('0' + the last 10 digits) — only for an input made of digits and phone punctuation
     * with 10–14 digits that is an Egyptian mobile. Null otherwise.
     */
    public static String canonicalPhone(String compact) {
        if (compact == null || !PHONE_CHARS.matcher(compact).matches()) return null;
        String digits = compact.replaceAll("[^0-9]", "");
        if (digits.length() < 10 || digits.length() > 14) return null;
        String canonical = "0" + digits.substring(digits.length() - 10);
        return EG_MOBILE.matcher(canonical).matches() ? canonical : null;
    }

    static String likeEscape(String s) {
        return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private static List<Interpretation> dedupe(List<Interpretation> in) {
        Set<Interpretation> seen = new LinkedHashSet<>(in);
        return new ArrayList<>(seen);
    }
}
