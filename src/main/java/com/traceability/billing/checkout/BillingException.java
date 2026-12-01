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
            "تعذّر فتح صفحة الدفع. لم يتم خصم أي مبلغ — حاول مرة أخرى.");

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
