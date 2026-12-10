package com.traceability.billing.freegate;

import com.traceability.ApiException;
import org.springframework.http.HttpStatus;

/** Free / paid plan gate refusals (EN + formal AR). */
public class FreeGateException extends ApiException {

    public enum Code {
        GATE_NOT_OPEN(HttpStatus.CONFLICT, "There's nothing to set up for the Free plan right now.",
            "لا يوجد ما يلزم إعداده للباقة المجانية الآن."),
        GATE_NOT_APPLIED(HttpStatus.CONFLICT, "Your Free plan choice hasn't been applied yet.",
            "لم يُطبَّق اختيارك للباقة المجانية بعد."),
        INVALID_STEP(HttpStatus.BAD_REQUEST, "That step doesn't exist.", "هذه الخطوة غير موجودة."),
        ACK_REQUIRED(HttpStatus.BAD_REQUEST, "Tick the box to confirm you understand what changes.",
            "يُرجى تحديد المربع لتأكيد أنك تدرك ما سيتغير."),
        NO_MAIN_WAREHOUSE(HttpStatus.CONFLICT, "Your store has no main warehouse to keep.",
            "لا يوجد مستودع رئيسي في متجرك للاحتفاظ به."),
        LOCATION_NOT_KEEPABLE(HttpStatus.CONFLICT,
            "Your main warehouse holds your Shopify stock, so it's the location you keep on Free.",
            "يحتوي مستودعك الرئيسي على مخزون Shopify، لذا فهو الموقع الذي تحتفظ به في الباقة المجانية."),
        CHOICE_DOES_NOT_FIT(HttpStatus.CONFLICT, "Your choice keeps more pieces than the Free plan allows.",
            "يحتفظ اختيارك بقطع أكثر مما تسمح به الباقة المجانية."),
        REMIND_RATE_LIMITED(HttpStatus.TOO_MANY_REQUESTS,
            "The owner was reminded in the last hour. You can remind them again later.",
            "تم تذكير المالك خلال الساعة الماضية. يمكنك تذكيره مرة أخرى لاحقًا."),
        NOTHING_TO_CHOOSE(HttpStatus.CONFLICT, "There's no plan change that puts pieces aside — nothing to choose.",
            "لا يوجد تغيير في الباقة يتطلب وضع قطع جانبًا — لا يوجد ما تختاره."),
        VARIANT_TOO_BIG(HttpStatus.CONFLICT, "Too big for the room left — scan part of it instead.",
            "أكبر من المساحة المتبقية — يُرجى مسح جزء منه بدلًا من ذلك."),
        USERS_NOT_PICKABLE(HttpStatus.CONFLICT, "Your plan allows one user — you, the owner.",
            "تسمح باقتك بمستخدم واحد — أنت، المالك."),
        LOCATIONS_NOT_PICKABLE(HttpStatus.CONFLICT, "Your plan allows one location — your main warehouse.",
            "تسمح باقتك بموقع واحد — مستودعك الرئيسي."),
        TOO_MANY_USERS(HttpStatus.CONFLICT, "That's more users than your plan allows.",
            "هذا عدد مستخدمين أكبر مما تسمح به باقتك."),
        TOO_MANY_LOCATIONS(HttpStatus.CONFLICT, "That's more locations than your plan allows.",
            "هذا عدد مواقع أكبر مما تسمح به باقتك."),
        UNKNOWN_USER(HttpStatus.BAD_REQUEST, "One of those users isn't an active user of your store.",
            "أحد هؤلاء المستخدمين ليس مستخدمًا نشطًا في متجرك."),
        UNKNOWN_LOCATION(HttpStatus.BAD_REQUEST, "One of those locations isn't a location of your store.",
            "أحد هذه المواقع ليس موقعًا في متجرك.");

        final HttpStatus status;
        final String en;
        final String ar;

        Code(HttpStatus status, String en, String ar) {
            this.status = status;
            this.en = en;
            this.ar = ar;
        }
    }

    private final Code code;

    public FreeGateException(Code code) {
        super(code.name(), code.en, code.ar, code.status);
        this.code = code;
    }

    public Code code() {
        return code;
    }
}
