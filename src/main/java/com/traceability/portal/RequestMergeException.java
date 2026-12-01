package com.traceability.portal;

import com.traceability.ApiException;
import org.springframework.http.HttpStatus;

/**
 * Merge exchange requests (2026-12-01) — why requests can't be approved together, as {@code {code, message_en,
 * message_ar}} (ApiExceptionHandler). The codes double as the list / drawer's {@code blockedReason}.
 */
public class RequestMergeException extends ApiException {

    public static final String NOT_REQUESTED = "MERGE_NOT_REQUESTED";
    public static final String NOT_SAME_ORDER = "MERGE_NOT_SAME_ORDER";
    public static final String MIXED_TYPES = "MERGE_MIXED_TYPES";
    public static final String NOT_EXCHANGE = "MERGE_NOT_EXCHANGE";
    public static final String DIFFERENT_KIND = "MERGE_DIFFERENT_KIND";
    public static final String OTHER_COURIER = "MERGE_OTHER_COURIER";
    public static final String DIFFERENT_ADDRESS = "MERGE_DIFFERENT_ADDRESS";
    public static final String REFUND_DETAILS = "MERGE_REFUND_DETAILS";
    public static final String TOO_MANY_ITEMS = "MERGE_TOO_MANY_ITEMS";
    public static final String COD_LIMIT = "MERGE_COD_LIMIT";
    public static final String TOO_FEW = "MERGE_TOO_FEW";

    private RequestMergeException(String code, String en, String ar, HttpStatus status) {
        super(code, en, ar, status);
    }

    /** The coded refusal for {@code code} (409, except TOO_FEW: 400). */
    public static RequestMergeException of(String code) {
        return switch (code) {
            case NOT_REQUESTED -> conflict(code,
                "Only requests still waiting for approval can be approved together.",
                "يمكن الموافقة معًا فقط على الطلبات التي ما زالت بانتظار الموافقة.");
            case NOT_SAME_ORDER -> conflict(code,
                "These requests are for different orders.",
                "هذه الطلبات لطلبات شراء مختلفة.");
            case MIXED_TYPES -> conflict(code,
                "A return and an exchange can't be approved together — approve them one by one.",
                "لا يمكن الموافقة على إرجاع واستبدال معًا — وافق عليهما كلٌّ على حدة.");
            case NOT_EXCHANGE -> conflict(code,
                "Only exchanges can be approved together.",
                "يمكن الموافقة معًا على طلبات الاستبدال فقط.");
            case DIFFERENT_KIND -> conflict(code,
                "A defect replacement and a size or color swap can't be approved together.",
                "لا يمكن الموافقة معًا على استبدال لعيب واستبدال مقاس أو لون.");
            case OTHER_COURIER -> conflict(code,
                "This order was shipped with another courier — approve the requests one by one.",
                "تم شحن هذا الطلب مع شركة شحن أخرى — وافق على الطلبات كلٌّ على حدة.");
            case DIFFERENT_ADDRESS -> conflict(code,
                "The requests have different pickup addresses, so they can't share one courier trip.",
                "عناوين الاستلام مختلفة في الطلبات، لذلك لا يمكن أن تكون في رحلة شحن واحدة.");
            case REFUND_DETAILS -> conflict(code,
                "A request holds the customer's refund details — approve the requests one by one.",
                "أحد الطلبات يحتوي على بيانات استرداد العميل — وافق على الطلبات كلٌّ على حدة.");
            case TOO_MANY_ITEMS -> conflict(code,
                "One courier trip can carry at most 10 items.",
                "يمكن لرحلة شحن واحدة أن تحمل 10 قطع كحد أقصى.");
            case COD_LIMIT -> conflict(code,
                "Together, the amount to collect is more than the courier can collect (EGP 30,000).",
                "المبلغ المطلوب تحصيله معًا أكبر مما يمكن لشركة الشحن تحصيله (30,000 جنيه).");
            case TOO_FEW -> new RequestMergeException(code,
                "Choose at least two requests to approve together.",
                "اختر طلبين على الأقل للموافقة عليهما معًا.", HttpStatus.BAD_REQUEST);
            default -> throw new IllegalArgumentException(code);
        };
    }

    private static RequestMergeException conflict(String code, String en, String ar) {
        return new RequestMergeException(code, en, ar, HttpStatus.CONFLICT);
    }
}
