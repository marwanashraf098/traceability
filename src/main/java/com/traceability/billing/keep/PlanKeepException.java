package com.traceability.billing.keep;

import com.traceability.ApiException;
import org.springframework.http.HttpStatus;

/** Kashier S7b — the keep picker's refusals (EN + AR). */
public class PlanKeepException extends ApiException {

    public enum Code {
        NO_KEEP_BOUNDARY("There's no plan change coming up — nothing to choose.",
            "لا يوجد تغيير قادم في الباقة — لا يوجد ما تختاره."),
        KEEP_BOUNDARY_CHANGED("Your plan change changed — reload and choose again.",
            "تغيّر تغيير باقتك — أعد التحميل واختر من جديد."),
        KEEP_INVALID_CHOICE("Something in your choice isn't in your account any more — reload and choose again.",
            "شيء مما اخترته لم يعد في حسابك — أعد التحميل واختر من جديد."),
        /** Lookup: a piece held by the plan is released only by an upgrade. */
        PIECE_PLAN_HELD("Held by your plan — upgrade to sell it.",
            "محجوزة بسبب باقتك — قم بالترقية لبيعها.");

        final String en;
        final String ar;

        Code(String en, String ar) {
            this.en = en;
            this.ar = ar;
        }
    }

    private final Code code;

    public PlanKeepException(Code code) {
        super(code.name(), code.en, code.ar, HttpStatus.CONFLICT);
        this.code = code;
    }

    public Code code() {
        return code;
    }
}
