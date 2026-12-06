package com.traceability.billing.checkout;

import com.traceability.ApiException;
import org.springframework.http.HttpStatus;

/** Kashier S4 — a refused billing request: {code, message_en, message_ar} (ApiExceptionHandler). Never carries Kashier data. */
public class BillingException extends ApiException {

    public enum Code {
        INVALID_PLAN(HttpStatus.BAD_REQUEST,
            "Pick one of the paid plans.",
            "اختر إحدى الباقات المدفوعة."),
        ALREADY_SUBSCRIBED(HttpStatus.CONFLICT,
            "You already have a paid plan.",
            "لديك باقة مدفوعة بالفعل."),
        CHECKOUT_IN_PROGRESS(HttpStatus.CONFLICT,
            "A payment for another plan is still open. Finish it, or try again in 30 minutes.",
            "هناك عملية دفع لباقة أخرى ما زالت مفتوحة. أكملها أو حاول مرة أخرى بعد 30 دقيقة."),
        CHECKOUT_UNDER_REVIEW(HttpStatus.CONFLICT,
            "We're still checking your last payment. Contact support if this doesn't clear soon.",
            "ما زلنا نراجع عملية الدفع الأخيرة. تواصل مع الدعم إذا استمر ذلك."),
        PAYMENT_PAGE_UNAVAILABLE(HttpStatus.BAD_GATEWAY,
            "The payment page couldn't be opened. Nothing was charged — try again.",
            "تعذّر فتح صفحة الدفع. لم يتم خصم أي مبلغ — حاول مرة أخرى."),
        // S6a — Pay now / Use another card
        NOT_PAST_DUE(HttpStatus.CONFLICT,
            "There's no unpaid renewal to pay.",
            "لا يوجد تجديد غير مدفوع."),
        PAY_NOW_UNAVAILABLE(HttpStatus.CONFLICT,
            "This payment can't be paid here. Contact support.",
            "لا يمكن دفع هذه العملية من هنا. تواصل مع الدعم."),
        PAYMENT_IN_PROGRESS(HttpStatus.CONFLICT,
            "A payment is already being processed. Wait a few minutes and check again.",
            "هناك عملية دفع قيد المعالجة. انتظر بضع دقائق ثم تحقق مرة أخرى."),
        PAY_NOW_LIMIT(HttpStatus.TOO_MANY_REQUESTS,
            "You've tried your saved card 3 times today. Use another card, or try again tomorrow.",
            "حاولت الدفع ببطاقتك المحفوظة 3 مرات اليوم. استخدم بطاقة أخرى أو حاول غدًا."),
        NO_SAVED_CARD(HttpStatus.CONFLICT,
            "There's no saved card. Use another card.",
            "لا توجد بطاقة محفوظة. استخدم بطاقة أخرى."),
        // Change card (active subscribers)
        CARD_UPDATE_NOT_ACTIVE(HttpStatus.CONFLICT,
            "You can change your card once you're on a paid plan.",
            "يمكنك تغيير بطاقتك بعد الاشتراك في باقة مدفوعة."),
        CARD_UPDATE_PAST_DUE(HttpStatus.CONFLICT,
            "Your last renewal wasn't paid. Use \"Use another card\" in the payment box above.",
            "لم يتم دفع آخر تجديد. استخدم \"استخدام بطاقة أخرى\" في مربع الدفع بالأعلى."),
        CARD_UPDATE_UNAVAILABLE(HttpStatus.CONFLICT,
            "Your card can't be changed here. Contact support.",
            "لا يمكن تغيير بطاقتك من هنا. تواصل مع الدعم."),
        CARD_UPDATE_LIMIT(HttpStatus.TOO_MANY_REQUESTS,
            "You've started a card change 3 times today. Try again tomorrow.",
            "بدأت تغيير البطاقة 3 مرات اليوم. حاول مرة أخرى غدًا.");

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

    public BillingException(Code code) {
        super(code.name(), code.en, code.ar, code.status);
        this.code = code;
    }

    public Code code() {
        return code;
    }
}
