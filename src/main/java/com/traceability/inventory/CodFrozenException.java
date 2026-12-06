package com.traceability.inventory;

import com.traceability.ApiException;
import org.springframework.http.HttpStatus;

/**
 * Order status follows the waybill (ClickUp 123ru7v3w2k, 2026-12-06) — the COD edit is refused once the order's waybill
 * moved past 'created' ({@link FulfillService#isPhysicallyWithCourier}, the rule Hold and Cancel use): the courier
 * collects the COD it was booked with, so a new amount in Traced would only disagree with it. 409, body
 * {code: COD_FROZEN_WITH_COURIER, message_en, message_ar} (ApiExceptionHandler's ApiException handler).
 */
public class CodFrozenException extends ApiException {

    public static final String CODE = "COD_FROZEN_WITH_COURIER";
    public static final String MESSAGE_EN =
        "The courier already has this order — change the COD with the courier, not in Traced.";
    public static final String MESSAGE_AR =
        "الطلب مع شركة الشحن بالفعل — غيّر مبلغ الدفع عند الاستلام مع شركة الشحن، وليس في Traced.";

    public CodFrozenException() {
        super(CODE, MESSAGE_EN, MESSAGE_AR, HttpStatus.CONFLICT);
    }
}
