package com.traceability.portal;

import com.traceability.tenancy.TenantContext;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;

/**
 * Returns portal Step 4b — the merchant's portal settings (slug, enabled, auto-approve,
 * return window) and the per-variant non-returnable flag.
 *
 * Slug uniqueness under RLS: tenants.portal_slug has a GLOBAL UNIQUE constraint (V100). The
 * app_user session can only see its own tenant row, but constraint enforcement is not subject
 * to RLS — the unique index is checked against every row. So updating our own row to a slug
 * another tenant already holds raises a unique violation, mapped to 409. No cross-tenant read
 * and no SECURITY DEFINER function is involved.
 */
@Service
public class PortalSettingsService {

    static final Set<String> RESERVED = Set.of(
        "api", "admin", "app", "www", "returns", "static", "assets", "auth", "login", "demo", "help", "support", "status");
    private static final java.util.regex.Pattern SLUG = java.util.regex.Pattern.compile("^[a-z0-9-]{3,40}$");
    private static final String SLUG_UNIQUE = "tenants_portal_slug_unique";

    static final String LOGO_PREFIX = "https://cdn.shopify.com/";
    private static final java.util.regex.Pattern COLOR = java.util.regex.Pattern.compile("^#[0-9A-Fa-f]{6}$");
    static final int POLICY_MAX = 2000;

    /** P1 (V159): the portal font families — the same list as the tenants_portal_font_family CHECK. */
    public static final List<String> FONTS =
        List.of("cairo", "tajawal", "ibm-plex-sans-arabic", "almarai", "readex-pro");

    /**
     * PUT body. Full replace: a branding field that is absent or blank is stored as NULL.
     * The 4-argument constructor is the Step 4b shape (no branding).
     * returnLocationId (Step 4c-2): the Bosta pickup location returns go back to. Unlike the
     * branding fields it is NOT full-replace — absent/blank leaves the saved location as it is.
     * pickupBooking (Step 4c-3): "Book Bosta pickups when I approve". Also not full-replace —
     * absent leaves it as it is. Switching it on needs an active Bosta account and a saved
     * return location.
     * refundMethods (P2, V160): the portal's refund methods, a subset of RefundDetails.METHODS
     * (stored in that order, no duplicates); [] = the portal never asks. Not full-replace — absent
     * leaves them as they are.
     * font (P1, V159): one of {@link #FONTS}. Not full-replace — absent leaves it as it is. The
     * uploaded logo has its own endpoints (PortalLogoService) and is never touched here.
     * titleEn / titleAr (V281): the portal's step-1 heading per language. Not full-replace — absent (null) leaves it
     * as it is; "" (or only spaces) clears it (the portal then shows that language's default). See {@link #cleanTitle}.
     * refundsEnabled (V281): "Allow returns (refunds)". Not full-replace — absent leaves it as it is. Off makes the portal
     * exchange-only; at least one of returns / exchanges stays on, checked on the FINAL state of this PUT (after the
     * booking cascade, which may switch exchanges off) → 409 RETURNS_NEEDS_EXCHANGES on refundsEnabled, nothing saved.
     * Requests already open are never touched.
     */
    public record Settings(String slug, Boolean enabled, Boolean autoApprove, Integer returnWindowDays,
                           String logoUrl, String brandColor, String policyText, String returnLocationId,
                           Boolean pickupBooking, Boolean exchangesEnabled, String font,
                           List<String> refundMethods, Boolean requirePhotos, String titleEn, String titleAr,
                           Boolean refundsEnabled) {
        /** The V281 slice-1 shape (no returns switch): leaves "Allow returns" as it is. */
        public Settings(String slug, Boolean enabled, Boolean autoApprove, Integer returnWindowDays,
                        String logoUrl, String brandColor, String policyText, String returnLocationId,
                        Boolean pickupBooking, Boolean exchangesEnabled, String font, List<String> refundMethods,
                        Boolean requirePhotos, String titleEn, String titleAr) {
            this(slug, enabled, autoApprove, returnWindowDays, logoUrl, brandColor, policyText, returnLocationId,
                pickupBooking, exchangesEnabled, font, refundMethods, requirePhotos, titleEn, titleAr, null);
        }

        /** The P3 shape (no portal title — V281): leaves the saved titles as they are. */
        public Settings(String slug, Boolean enabled, Boolean autoApprove, Integer returnWindowDays,
                        String logoUrl, String brandColor, String policyText, String returnLocationId,
                        Boolean pickupBooking, Boolean exchangesEnabled, String font, List<String> refundMethods,
                        Boolean requirePhotos) {
            this(slug, enabled, autoApprove, returnWindowDays, logoUrl, brandColor, policyText, returnLocationId,
                pickupBooking, exchangesEnabled, font, refundMethods, requirePhotos, null, null, null);
        }

        /** The P2 shape (no photo switch — P3): leaves it as it is. */
        public Settings(String slug, Boolean enabled, Boolean autoApprove, Integer returnWindowDays,
                        String logoUrl, String brandColor, String policyText, String returnLocationId,
                        Boolean pickupBooking, Boolean exchangesEnabled, String font, List<String> refundMethods) {
            this(slug, enabled, autoApprove, returnWindowDays, logoUrl, brandColor, policyText, returnLocationId,
                pickupBooking, exchangesEnabled, font, refundMethods, null);
        }

        /** The P1 shape (no refund methods — P2): leaves the saved methods as they are. */
        public Settings(String slug, Boolean enabled, Boolean autoApprove, Integer returnWindowDays,
                        String logoUrl, String brandColor, String policyText, String returnLocationId,
                        Boolean pickupBooking, Boolean exchangesEnabled, String font) {
            this(slug, enabled, autoApprove, returnWindowDays, logoUrl, brandColor, policyText, returnLocationId,
                pickupBooking, exchangesEnabled, font, null, null);
        }

        /** The Step 5c shape (no font — P1): leaves the saved font as it is. */
        public Settings(String slug, Boolean enabled, Boolean autoApprove, Integer returnWindowDays,
                        String logoUrl, String brandColor, String policyText, String returnLocationId,
                        Boolean pickupBooking, Boolean exchangesEnabled) {
            this(slug, enabled, autoApprove, returnWindowDays, logoUrl, brandColor, policyText, returnLocationId,
                pickupBooking, exchangesEnabled, null);
        }

        public Settings(String slug, Boolean enabled, Boolean autoApprove, Integer returnWindowDays,
                        String logoUrl, String brandColor, String policyText, String returnLocationId,
                        Boolean pickupBooking) {
            this(slug, enabled, autoApprove, returnWindowDays, logoUrl, brandColor, policyText, returnLocationId,
                pickupBooking, null);
        }

        public Settings(String slug, Boolean enabled, Boolean autoApprove, Integer returnWindowDays) {
            this(slug, enabled, autoApprove, returnWindowDays, null, null, null, null, null);
        }

        public Settings(String slug, Boolean enabled, Boolean autoApprove, Integer returnWindowDays,
                        String logoUrl, String brandColor, String policyText) {
            this(slug, enabled, autoApprove, returnWindowDays, logoUrl, brandColor, policyText, null, null);
        }

        public Settings(String slug, Boolean enabled, Boolean autoApprove, Integer returnWindowDays,
                        String logoUrl, String brandColor, String policyText, String returnLocationId) {
            this(slug, enabled, autoApprove, returnWindowDays, logoUrl, brandColor, policyText, returnLocationId, null);
        }
    }

    /**
     * A 400/409 tied to one field, so the settings page can show the error next to it.
     * {@code field} is null when the error isn't about a single field; {@code code} is stable
     * for the client, the reason is the English message.
     */
    public static class FieldException extends ResponseStatusException {
        private final String field;
        private final String code;

        public FieldException(HttpStatus status, String field, String code, String message) {
            super(status, message);
            this.field = field;
            this.code = code;
        }

        public String field() { return field; }
        public String code()  { return code; }
    }

    private final JdbcTemplate jdbc;

    public PortalSettingsService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> get() {
        UUID tenantId = TenantContext.require();
        Map<String, Object> t = jdbc.queryForMap(
            "SELECT portal_slug, portal_enabled, portal_auto_approve, customer_return_window_days, " +
            "       portal_logo_url, portal_brand_color, portal_policy_text, portal_pickup_booking, " +
            "       portal_exchanges_enabled, portal_exchanges_since, portal_font, portal_logo_asset_id, name, " +
            "       portal_refund_methods, portal_require_photos, portal_title_en, portal_title_ar, " +
            "       portal_refunds_enabled " +
            "FROM tenants WHERE id = ?", tenantId);
        Map<String, Object> location = jdbc.queryForList(
            "SELECT return_business_location_id, return_business_location_name FROM courier_accounts " +
            "WHERE tenant_id = ? AND provider = 'bosta' AND status = 'active' LIMIT 1", tenantId)
            .stream().findFirst().map(m -> (Map<String, Object>) new HashMap<>(m)).orElse(Map.of());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("slug", t.get("portal_slug"));
        body.put("enabled", t.get("portal_enabled"));
        body.put("autoApprove", t.get("portal_auto_approve"));
        body.put("returnWindowDays", t.get("customer_return_window_days"));
        body.put("logoUrl", t.get("portal_logo_url"));
        body.put("brandColor", t.get("portal_brand_color"));
        body.put("policyText", t.get("portal_policy_text"));
        // Read-only (no switch yet): tenants.portal_pickup_booking. "pickupBooking" is the key the
        // merchant UI already reads for its approve-footer copy; "portalPickupBooking" is the
        // Step 4c-2 name for the same value.
        body.put("pickupBooking", t.get("portal_pickup_booking"));
        body.put("portalPickupBooking", t.get("portal_pickup_booking"));
        body.put("returnLocationId", location.get("return_business_location_id"));
        body.put("returnLocationName", location.get("return_business_location_name"));
        // Step 4c-3: lets the merchant UI say why the booking switch is disabled.
        body.put("bostaConnected", !location.isEmpty());
        // Step 5c: "Allow exchanges" and when it was last switched on ("Book now" for older approvals).
        body.put("exchangesEnabled", t.get("portal_exchanges_enabled"));
        body.put("exchangesSince", t.get("portal_exchanges_since"));
        // P1 (V159): the font, and the uploaded logo (null when none) — its bytes come from
        // GET /tenant/portal-settings/logo; "version" changes whenever the logo does.
        body.put("font", t.get("portal_font"));
        body.put("storeName", t.get("name"));   // the settings preview's wordmark
        body.put("refundMethods", textArray(t.get("portal_refund_methods")));
        body.put("requirePhotos", Boolean.TRUE.equals(t.get("portal_require_photos")));
        body.put("logo", uploadedLogo(tenantId, (UUID) t.get("portal_logo_asset_id"), (String) t.get("portal_slug")));
        // V281 — keys only when not the default, so a store that never touched them reads exactly as before (golden):
        // the portal title per language, present only when set (absent = the portal's default heading) ...
        if (t.get("portal_title_en") != null) body.put("titleEn", t.get("portal_title_en"));
        if (t.get("portal_title_ar") != null) body.put("titleAr", t.get("portal_title_ar"));
        // ... and "Allow returns (refunds)", present (false) only when off — the portal is then exchange-only.
        if (Boolean.FALSE.equals(t.get("portal_refunds_enabled"))) body.put("refundsEnabled", false);
        return body;
    }

    @Transactional
    public Map<String, Object> update(Settings s) {
        return update(s, null);
    }

    /**
     * {@code returnLocation}: already validated against Bosta by ReturnLocationService (outside
     * this transaction), or null to leave the saved return location unchanged.
     */
    @Transactional
    public Map<String, Object> update(Settings s, ReturnLocationService.Location returnLocation) {
        UUID tenantId = TenantContext.require();
        if (s == null || s.enabled() == null || s.autoApprove() == null || s.returnWindowDays() == null) {
            throw bad(null, "REQUIRED", "enabled, autoApprove and returnWindowDays are required.");
        }
        String slug = s.slug() == null || s.slug().isBlank() ? null : s.slug().trim().toLowerCase(Locale.ROOT);
        if (slug != null && !SLUG.matcher(slug).matches()) {
            throw bad("slug", "SLUG_FORMAT", "The address must be 3–40 characters: lowercase letters, digits and hyphens.");
        }
        if (slug != null && RESERVED.contains(slug)) {
            throw bad("slug", "SLUG_RESERVED", "That address is reserved. Please choose another.");
        }
        if (s.enabled() && slug == null) {
            throw bad("slug", "SLUG_REQUIRED", "Choose an address before turning the returns portal on.");
        }
        if (s.returnWindowDays() < 1 || s.returnWindowDays() > 90) {
            throw bad("returnWindowDays", "WINDOW_RANGE", "The return window must be between 1 and 90 days.");
        }
        // Branding — the same rules as V103's CHECKs, answered as 400s before the UPDATE.
        String logoUrl = blankToNull(s.logoUrl());
        if (logoUrl != null && !logoUrl.startsWith(LOGO_PREFIX)) {
            throw bad("logoUrl", "LOGO_URL", "The logo link must start with " + LOGO_PREFIX);
        }
        String brandColor = blankToNull(s.brandColor());
        if (brandColor != null && !COLOR.matcher(brandColor).matches()) {
            throw bad("brandColor", "BRAND_COLOR", "The brand colour must be a hex colour like #1A2B3C.");
        }
        List<String> refundMethods = null;
        if (s.refundMethods() != null) {
            if (s.refundMethods().stream().anyMatch(m -> m == null || !RefundDetails.METHODS.contains(m))) {
                throw bad("refundMethods", "REFUND_METHODS", "Choose refund methods from the list.");
            }
            refundMethods = RefundDetails.METHODS.stream().filter(s.refundMethods()::contains).toList();
        }
        String font = blankToNull(s.font());
        if (font != null && !FONTS.contains(font)) {
            throw bad("font", "FONT", "Choose one of the listed fonts.");
        }
        String titleEn = cleanTitle(s.titleEn(), "titleEn");
        String titleAr = cleanTitle(s.titleAr(), "titleAr");
        String policyText = s.policyText() == null || s.policyText().isBlank() ? null : s.policyText();
        if (policyText != null && policyText.length() > POLICY_MAX) {
            throw bad("policyText", "POLICY_LENGTH", "The return policy can be at most " + POLICY_MAX + " characters.");
        }
        try {
            jdbc.update(
                "UPDATE tenants SET portal_slug = ?, portal_enabled = ?, portal_auto_approve = ?, " +
                "    customer_return_window_days = ?, portal_logo_url = ?, portal_brand_color = ?, " +
                "    portal_policy_text = ? WHERE id = ?",
                slug, s.enabled(), s.autoApprove(), s.returnWindowDays(), logoUrl, brandColor, policyText, tenantId);
        } catch (DuplicateKeyException e) {
            if (String.valueOf(e.getMessage()).contains(SLUG_UNIQUE)) {
                throw new FieldException(HttpStatus.CONFLICT, "slug", "SLUG_TAKEN", "That address is already taken.");
            }
            throw e;
        }
        if (returnLocation != null) {
            jdbc.update(
                "UPDATE courier_accounts SET return_business_location_id = ?, return_business_location_name = ? " +
                "WHERE tenant_id = ? AND provider = 'bosta' AND status = 'active'",
                returnLocation.id(), returnLocation.name(), tenantId);
        }
        if (font != null) jdbc.update("UPDATE tenants SET portal_font = ? WHERE id = ?", font, tenantId);
        if (refundMethods != null) {
            jdbc.update("UPDATE tenants SET portal_refund_methods = ?::text[] WHERE id = ?",
                refundMethods.toArray(new String[0]), tenantId);
        }
        // V281: the portal title — not full-replace; absent leaves it, "" clears it (stored NULL).
        if (titleEn != null) jdbc.update("UPDATE tenants SET portal_title_en = NULLIF(?, '') WHERE id = ?", titleEn, tenantId);
        if (titleAr != null) jdbc.update("UPDATE tenants SET portal_title_ar = NULLIF(?, '') WHERE id = ?", titleAr, tenantId);
        // P3: "Require photos" — not full-replace; absent leaves it as it is.
        if (s.requirePhotos() != null) {
            jdbc.update("UPDATE tenants SET portal_require_photos = ? WHERE id = ?", s.requirePhotos(), tenantId);
        }
        if (s.refundsEnabled() != null) {
            jdbc.update("UPDATE tenants SET portal_refunds_enabled = ? WHERE id = ?", s.refundsEnabled(), tenantId);
        }
        if (s.pickupBooking() != null) setPickupBooking(tenantId, s.pickupBooking());
        if (s.exchangesEnabled() != null) setExchanges(tenantId, s.exchangesEnabled());
        // V281: at least one of returns / exchanges stays on — the FINAL state, after the booking cascade (booking off
        // switches exchanges off on a store without other couriers). Throwing rolls the whole PUT back.
        if (!Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT portal_refunds_enabled OR portal_exchanges_enabled FROM tenants WHERE id = ?", Boolean.class, tenantId))) {
            throw new FieldException(HttpStatus.CONFLICT, "refundsEnabled", "RETURNS_NEEDS_EXCHANGES",
                "Keep returns or exchanges on — customers need at least one.");
        }
        return get();
    }

    /**
     * The uploaded logo, or null. "url" is the public versioned URL the portal uses (the same as
     * /config's logoUrl; null while there's no slug); "version" is its ?v=. Not "logoUrl": that key
     * is the Shopify Files link the merchant edits.
     */
    /** A text[] column as a List (empty for NULL). */
    static List<String> textArray(Object v) {
        if (v == null) return List.of();
        try {
            Object a = v instanceof java.sql.Array arr ? arr.getArray() : v;
            return a instanceof String[] strings ? List.of(strings) : List.of();
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private Map<String, Object> uploadedLogo(UUID tenantId, UUID assetId, String slug) {
        if (assetId == null) return null;
        return jdbc.query(
            "SELECT content_type, size_bytes, width, height, sha256 FROM portal_assets WHERE tenant_id = ? AND id = ?",
            (rs, i) -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("contentType", rs.getString("content_type"));
                m.put("sizeBytes", rs.getInt("size_bytes"));
                m.put("width", rs.getInt("width"));
                m.put("height", rs.getInt("height"));
                m.put("version", PortalLogoService.version(rs.getString("sha256")));
                m.put("url", slug == null ? null : PortalLogoService.publicUrl(slug, rs.getString("sha256")));
                return m;
            }, tenantId, assetId).stream().findFirst().orElse(null);
    }

    /** V281: the longest portal title, per language (also tenants_portal_title_*_length). */
    public static final int TITLE_MAX = 60;

    /**
     * V281 — a portal title as the merchant typed it, made plain: null = not sent (keep the saved one); "" = clear it;
     * else trimmed with every run of whitespace collapsed to one space, at most {@link #TITLE_MAX} characters (code
     * points, as Postgres char_length counts). Line breaks, control characters and bidi embedding / override / isolate
     * marks are refused (400 TITLE_FORMAT) — a heading is one line of plain text; it is only ever rendered as React
     * text, never as HTML. Arabic joiners (ZWJ / ZWNJ) are kept.
     */
    static String cleanTitle(String raw, String field) {
        if (raw == null) return null;
        for (int i = 0; i < raw.length(); ) {
            int cp = raw.codePointAt(i);
            boolean bidi = (cp >= 0x202A && cp <= 0x202E) || (cp >= 0x2066 && cp <= 0x2069);
            if (Character.isISOControl(cp) || cp == 0x2028 || cp == 0x2029 || bidi) {
                throw bad(field, "TITLE_FORMAT", "The title must be one line of plain text.");
            }
            i += Character.charCount(cp);
        }
        String clean = raw.replaceAll("(?U)\\s+", " ").strip();
        if (clean.codePointCount(0, clean.length()) > TITLE_MAX) {
            throw bad(field, "TITLE_LENGTH", "The title can be at most " + TITLE_MAX + " characters.");
        }
        return clean;
    }

    /**
     * Step 4c-3 — the booking switch. On needs an active Bosta account with a saved return
     * location (checked after this PUT's own location change). Switching it on stamps
     * portal_pickup_booking_since, so the booking sweeper only picks up approvals from then on.
     */
    private void setPickupBooking(UUID tenantId, boolean on) {
        if (on) {
            Map<String, Object> account = jdbc.queryForList(
                "SELECT return_business_location_id FROM courier_accounts " +
                "WHERE tenant_id = ? AND provider = 'bosta' AND status = 'active' LIMIT 1", tenantId)
                .stream().findFirst().orElse(null);
            if (account == null) {
                throw new FieldException(HttpStatus.CONFLICT, "pickupBooking", "BOOKING_NEEDS_BOSTA",
                    "Connect Bosta before turning on pickup booking.");
            }
            if (account.get("return_business_location_id") == null) {
                throw new FieldException(HttpStatus.CONFLICT, "pickupBooking", "BOOKING_NEEDS_RETURN_LOCATION",
                    "Choose where returns go back to before turning on pickup booking.");
            }
        }
        // Step 5c: exchanges are booked through pickup booking — switching it off switches them off.
        // G4b fix: unless the store accepts returns for other couriers — those exchanges don't need Bosta
        // (Bosta orders then stop being offered an exchange: PortalService.exchangesForOrder).
        if (!on) jdbc.update("UPDATE tenants SET portal_exchanges_enabled = false " +
            "WHERE id = ? AND NOT portal_generic_returns_enabled", tenantId);
        jdbc.update(
            "UPDATE tenants SET portal_pickup_booking = ?, " +
            "    portal_pickup_booking_since = CASE WHEN ? AND NOT portal_pickup_booking THEN now() " +
            "                                       ELSE portal_pickup_booking_since END " +
            "WHERE id = ?", on, on, tenantId);
    }

    /**
     * Step 5c — "Allow exchanges". On needs Bosta pickup booking on (after this PUT's own booking
     * change), an active Bosta account and a saved return location. Switching it on stamps
     * portal_exchanges_since, so the booking sweeper books only exchanges approved from then on.
     * G4b fix: a store that accepts returns for other couriers (portal_generic_returns_enabled) may switch it
     * on without Bosta — those exchanges are booked by the merchant; its Bosta orders are offered an exchange
     * only while Bosta pickup booking is on (PortalService.exchangesForOrder).
     */
    private void setExchanges(UUID tenantId, boolean on) {
        boolean otherCouriers = Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT portal_generic_returns_enabled FROM tenants WHERE id = ?", Boolean.class, tenantId));
        if (on && !otherCouriers) {
            Map<String, Object> account = jdbc.queryForList(
                "SELECT return_business_location_id FROM courier_accounts " +
                "WHERE tenant_id = ? AND provider = 'bosta' AND status = 'active' LIMIT 1", tenantId)
                .stream().findFirst().orElse(null);
            if (account == null) {
                throw new FieldException(HttpStatus.CONFLICT, "exchangesEnabled", "EXCHANGES_NEEDS_BOSTA",
                    "Connect Bosta before allowing exchanges.");
            }
            if (account.get("return_business_location_id") == null) {
                throw new FieldException(HttpStatus.CONFLICT, "exchangesEnabled", "EXCHANGES_NEEDS_RETURN_LOCATION",
                    "Choose where returns go back to before allowing exchanges.");
            }
            if (!Boolean.TRUE.equals(jdbc.queryForObject(
                    "SELECT portal_pickup_booking FROM tenants WHERE id = ?", Boolean.class, tenantId))) {
                throw new FieldException(HttpStatus.CONFLICT, "exchangesEnabled", "EXCHANGES_NEEDS_BOOKING",
                    "Turn on Bosta pickup booking before allowing exchanges.");
            }
        }
        jdbc.update(
            "UPDATE tenants SET portal_exchanges_enabled = ?, " +
            "    portal_exchanges_since = CASE WHEN ? AND NOT portal_exchanges_enabled THEN now() " +
            "                                  ELSE portal_exchanges_since END " +
            "WHERE id = ?", on, on, tenantId);
    }

    /**
     * GET /api/v1/variants — this tenant's variants with their non-returnable flag, optionally
     * filtered by product title, variant title or SKU (case-insensitive substring; % and _ are
     * matched literally). ORDER BY product title, variant title, id. {@code nonReturnableOnly}: only the variants
     * marked non-returnable (Settings' excluded-products list); search, order and paging unchanged.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> listVariants(String search, boolean nonReturnableOnly, int page, int size) {
        UUID tenantId = TenantContext.require();
        String pattern = search == null || search.isBlank() ? null
            : "%" + search.trim().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
        String where =
            "FROM variants v JOIN products pr ON pr.id = v.product_id AND pr.tenant_id = v.tenant_id " +
            "WHERE v.tenant_id = ? AND (?::text IS NULL OR pr.title ILIKE ? OR v.title ILIKE ? OR v.sku ILIKE ?) " +
            (nonReturnableOnly ? "AND v.non_returnable " : "");
        List<Map<String, Object>> items = jdbc.query(
            "SELECT v.id, pr.title AS product_title, v.title AS variant_title, v.sku, v.non_returnable " + where +
            "ORDER BY pr.title, v.title, v.id LIMIT ? OFFSET ?",
            (rs, i) -> {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", rs.getObject("id", UUID.class).toString());
                row.put("productTitle", rs.getString("product_title"));
                row.put("variantTitle", rs.getString("variant_title"));
                row.put("sku", rs.getString("sku"));
                row.put("nonReturnable", rs.getBoolean("non_returnable"));
                return row;
            },
            tenantId, pattern, pattern, pattern, pattern, size, page * size);
        Integer total = jdbc.queryForObject("SELECT COUNT(*) " + where, Integer.class,
            tenantId, pattern, pattern, pattern, pattern);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", items);
        result.put("total", total);
        return result;
    }

    /** PUT /api/v1/variants/{id}/non-returnable — 404 when the variant isn't this tenant's. */
    @Transactional
    public void setNonReturnable(UUID variantId, boolean value) {
        UUID tenantId = TenantContext.require();
        int updated = jdbc.update("UPDATE variants SET non_returnable = ? WHERE id = ? AND tenant_id = ?",
            value, variantId, tenantId);
        if (updated != 1) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Variant not found");
    }

    private static FieldException bad(String field, String code, String message) {
        return new FieldException(HttpStatus.BAD_REQUEST, field, code, message);
    }

    private static String blankToNull(String v) {
        return v == null || v.isBlank() ? null : v.trim();
    }
}
