package com.traceability.billing.entitlements;

import com.traceability.ApiException;
import org.springframework.http.HttpStatus;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Kashier S6b — a refused "add" or a feature not in the plan: {code, message_en, message_ar, details}
 * (ApiExceptionHandler). The limit codes carry {@code details = {dimension, limit, counted, adding, remaining}}.
 */
public class EntitlementException extends ApiException {

    public enum Code {
        PIECE_LIMIT_REACHED, USER_LIMIT_REACHED, LOCATION_LIMIT_REACHED, PLAN_FEATURE_LOCKED,
        LOCATION_NOT_EMPTY, LOCATION_CANNOT_BE_ARCHIVED, LOCATION_NOT_FOUND
    }

    private final Code code;
    private final Map<String, Object> details;

    private EntitlementException(Code code, String en, String ar, HttpStatus status, Map<String, Object> details) {
        super(code.name(), en, ar, status);
        this.code = code;
        this.details = details;
    }

    public Code code() { return code; }

    /** Null when there are none. */
    public Map<String, Object> details() { return details; }

    static EntitlementException limit(String dimension, int limit, long counted, int adding) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("dimension", dimension);
        d.put("limit", limit);
        d.put("counted", counted);
        d.put("adding", adding);
        d.put("remaining", Math.max(0, limit - counted));
        return switch (dimension) {
            case PlanUsage.PIECES -> new EntitlementException(Code.PIECE_LIMIT_REACHED,
                "This would take you past your plan's limit of " + limit + " pieces (" + counted + " now + " + adding
                    + " in this receipt). Receive fewer pieces, or upgrade your plan.",
                "هذا سيتجاوز حد باقتك وهو " + limit + " قطعة (" + counted + " الآن + " + adding
                    + " في هذا الاستلام). استلم قطعًا أقل أو قم بترقية باقتك.",
                HttpStatus.CONFLICT, d);
            case PlanUsage.USERS -> new EntitlementException(Code.USER_LIMIT_REACHED,
                "Your plan allows " + limit + (limit == 1 ? " user" : " users")
                    + ". Upgrade your plan to add another.",
                "باقتك تسمح بـ " + limit + " مستخدم. قم بترقية باقتك لإضافة مستخدم آخر.",
                HttpStatus.CONFLICT, d);
            case PlanUsage.LOCATIONS -> new EntitlementException(Code.LOCATION_LIMIT_REACHED,
                "Your plan allows " + limit + (limit == 1 ? " location" : " locations")
                    + ". Archive a location you no longer use, or upgrade your plan.",
                "باقتك تسمح بـ " + limit + " موقع. أرشف موقعًا لم تعد تستخدمه أو قم بترقية باقتك.",
                HttpStatus.CONFLICT, d);
            default -> throw new IllegalArgumentException("unknown dimension");
        };
    }

    /**
     * A feature the plan doesn't include (2026-12-10): 403 PLAN_FEATURE_LOCKED, details {feature, plans: [pro, max]} —
     * Analytics / Finances and Bazar POS are on Pro and Max only.
     */
    public static EntitlementException featureLocked(String feature) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("feature", feature);
        d.put("plans", java.util.List.of("pro", "max"));
        boolean bazar = Entitlements.FEATURE_BAZAR_POS.equals(feature);
        return new EntitlementException(Code.PLAN_FEATURE_LOCKED,
            bazar ? "Bazar POS is on the Pro and Max plans." : "Finances is on the Pro and Max plans.",
            bazar ? "نقطة بيع البازار متاحة في باقتَي Pro وMax." : "المالية متاحة في باقتَي Pro وMax.",
            HttpStatus.FORBIDDEN, d);
    }

    /**
     * "Archive location" refused (LocationController.archive): {@code pieces} physically there (LocationOccupancy), of
     * which {@code transferredOut} were moved there one way — those get a "Bring back" hint — and {@code openTransfers}
     * to or from it.
     */
    public static EntitlementException locationNotEmpty(long pieces, long transferredOut, long openTransfers) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("pieces", pieces);
        d.put("openTransfers", openTransfers);
        if (transferredOut > 0) d.put("transferredOut", transferredOut);
        // 2026-12-12: everything left here was moved here for good and nothing is open — the owner / manager may confirm
        // they're gone and archive (LocationController.archive, transferredOutGone). Present only then.
        if (transferredOut > 0 && transferredOut == pieces && openTransfers == 0) d.put("canConfirmGone", true);
        if (pieces == 0) {
            return new EntitlementException(Code.LOCATION_NOT_EMPTY,
                "A transfer to or from this location is still open. Close or cancel it before archiving the location.",
                "ما زال هناك نقل مفتوح إلى هذا الموقع أو منه. أغلقه أو ألغِه قبل أرشفة الموقع.",
                HttpStatus.CONFLICT, d);
        }
        String en = "This location still has " + pieces + (pieces == 1 ? " piece" : " pieces")
            + ". Move them or write them off before archiving it.";
        String ar = "هذا الموقع ما زال به " + pieces + " قطعة. انقلها أو اشطبها قبل أرشفة الموقع.";
        if (transferredOut > 0) {
            en += " " + transferredOut + (transferredOut == 1 ? " of them was" : " of them were")
                + " moved here for good — use Transfers › Bring back to return "
                + (transferredOut == 1 ? "it." : "them.");
            ar += " منها " + transferredOut + " قطعة نُقلت إلى هنا نقلًا دائمًا — استخدم «إرجاع للمخزن الرئيسي» "
                + "في صفحة النقل لإعادتها.";
        }
        return new EntitlementException(Code.LOCATION_NOT_EMPTY, en, ar, HttpStatus.CONFLICT, d);
    }

    public static EntitlementException cannotArchiveMain() {
        return new EntitlementException(Code.LOCATION_CANNOT_BE_ARCHIVED,
            "Your main warehouse and your default location can't be archived.",
            "لا يمكن أرشفة المستودع الرئيسي أو الموقع الافتراضي.", HttpStatus.CONFLICT, null);
    }

    public static EntitlementException locationNotFound() {
        return new EntitlementException(Code.LOCATION_NOT_FOUND,
            "Location not found.", "لم يتم العثور على الموقع.", HttpStatus.NOT_FOUND, null);
    }
}
