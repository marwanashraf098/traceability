package com.traceability.billing.plan;

import com.traceability.ApiException;
import org.springframework.http.HttpStatus;

/** Kashier S7a — a refused plan change: {code, message_en, message_ar} (ApiExceptionHandler). Never carries Kashier data. */
public class PlanChangeException extends ApiException {

    public enum Code {
        INVALID_PLAN(HttpStatus.BAD_REQUEST,
            "Pick one of the plans.",
            "اختر إحدى الباقات."),
        NO_CHANGE(HttpStatus.CONFLICT,
            "You're already on this plan.",
            "أنت بالفعل على هذه الباقة."),
        USE_CHECKOUT(HttpStatus.CONFLICT,
            "You don't have a paid plan yet — subscribe to a plan instead.",
            "ليس لديك باقة مدفوعة بعد — اشترك في باقة بدلًا من ذلك."),
        PAST_DUE(HttpStatus.CONFLICT,
            "Your last payment failed. Pay it first, then change your plan.",
            "فشلت آخر عملية دفع. ادفعها أولًا ثم غيّر باقتك."),
        NOT_AN_UPGRADE(HttpStatus.CONFLICT,
            "This change happens at the end of your billing period — schedule it instead.",
            "هذا التغيير يتم في نهاية فترة الفوترة — قم بجدولته بدلًا من ذلك."),
        NOT_A_SCHEDULED_CHANGE(HttpStatus.CONFLICT,
            "This change happens right away — use Upgrade.",
            "هذا التغيير يتم فورًا — استخدم الترقية."),
        RENEWAL_IN_PROGRESS(HttpStatus.CONFLICT,
            "Your renewal is being processed today. Try again after it's done.",
            "يتم تجديد اشتراكك اليوم. حاول مرة أخرى بعد انتهائه."),
        PAYMENT_IN_PROGRESS(HttpStatus.CONFLICT,
            "A payment is already being processed. Wait a few minutes and check again.",
            "هناك عملية دفع قيد المعالجة. انتظر بضع دقائق ثم تحقق مرة أخرى."),
        UPGRADE_IN_PROGRESS(HttpStatus.CONFLICT,
            "A payment for another plan is still open. Finish it, or try again in 30 minutes.",
            "هناك عملية دفع لباقة أخرى ما زالت مفتوحة. أكملها أو حاول مرة أخرى بعد 30 دقيقة."),
        PAYMENT_PAGE_UNAVAILABLE(HttpStatus.BAD_GATEWAY,
            "The payment page couldn't be opened. Nothing was charged — try again.",
            "تعذّر فتح صفحة الدفع. لم يتم خصم أي مبلغ — حاول مرة أخرى."),
        NO_SAVED_CARD(HttpStatus.CONFLICT,
            "There's no saved card for this subscription. Contact support.",
            "لا توجد بطاقة محفوظة لهذا الاشتراك. تواصل مع الدعم."),
        QUOTE_CHANGED(HttpStatus.CONFLICT,
            "The price changed since you opened this. Check the new amount and confirm again.",
            "تغيّر السعر منذ أن فتحت هذه الصفحة. راجع المبلغ الجديد ثم أكّد مرة أخرى."),
        UPGRADE_LIMIT(HttpStatus.TOO_MANY_REQUESTS,
            "Your card was declined 3 times today. Try again tomorrow.",
            "تم رفض بطاقتك 3 مرات اليوم. حاول مرة أخرى غدًا."),
        NOTHING_SCHEDULED(HttpStatus.CONFLICT,
            "There's no scheduled change to undo.",
            "لا يوجد تغيير مجدول لإلغائه."),
        ALREADY_CANCELLED(HttpStatus.CONFLICT,
            "Your plan is already set to end at the end of this period.",
            "باقتك مضبوطة بالفعل لتنتهي في نهاية هذه الفترة."),
        UNAVAILABLE(HttpStatus.CONFLICT,
            "Plan changes aren't available right now. Contact support.",
            "تغيير الباقة غير متاح الآن. تواصل مع الدعم.");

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

    public PlanChangeException(Code code) {
        super(code.name(), code.en, code.ar, code.status);
        this.code = code;
    }

    public Code code() {
        return code;
    }
}
