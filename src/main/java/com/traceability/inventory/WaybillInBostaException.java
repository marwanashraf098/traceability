package com.traceability.inventory;

import com.traceability.ApiException;
import org.springframework.http.HttpStatus;

/**
 * S1 (ClickUp 123ru7v34j5) — a pack path refused because the order's Bosta waybill is suspected (Bosta answered
 * "Delivery not found" once) or confirmed deleted in Bosta. 409 with {code, message_en, message_ar} (ApiExceptionHandler).
 * Codes: {@link PackSessionStore#WAYBILL_SUSPECTED_IN_BOSTA} / {@link PackSessionStore#WAYBILL_DELETED_IN_BOSTA}.
 */
public class WaybillInBostaException extends ApiException {

    /** Confirmed copy — the resolver's, without the order label. */
    static final String DELETED_EN = "This waybill was deleted in Bosta. Don't use it — put it to one side and give it to a manager.";
    static final String DELETED_AR = "هذه البوليصة حُذفت في Bosta. لا تستخدمها — ضعها جانباً وسلّمها للمدير.";

    private WaybillInBostaException(String code, String en, String ar) {
        super(code, en, ar, HttpStatus.CONFLICT);
    }

    public static WaybillInBostaException suspected() {
        return new WaybillInBostaException(PackSessionStore.WAYBILL_SUSPECTED_IN_BOSTA,
            WaybillResolver.SUSPECTED_IN_BOSTA_EN, WaybillResolver.SUSPECTED_IN_BOSTA_AR);
    }

    public static WaybillInBostaException deleted() {
        return new WaybillInBostaException(PackSessionStore.WAYBILL_DELETED_IN_BOSTA, DELETED_EN, DELETED_AR);
    }

    /** By the code {@link PackSessionStore#openWaybillDeletedInBosta} / {@link FulfillService} answer. */
    static WaybillInBostaException of(String code) {
        return PackSessionStore.WAYBILL_SUSPECTED_IN_BOSTA.equals(code) ? suspected() : deleted();
    }
}
