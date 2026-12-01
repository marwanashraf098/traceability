package com.traceability.inventory;

import org.springframework.http.HttpStatus;

/**
 * Thrown for FR-22 transfer "command" failures (create/reconcile/close — not the scan
 * family, which returns a ScanOutResult/ScanBackResult rejected() value instead, mirroring
 * FulfillService.scan()). ApiExceptionHandler maps this to {code, message_en, message_ar} —
 * one handler for every code, same shape as ShopifyOAuthException.
 */
public class TransferException extends RuntimeException {

    public enum Code {
        TRANSFER_NOT_FOUND,
        TRANSFER_NOT_PREPARING,
        TRANSFER_NOT_SENT,
        TRANSFER_NOT_RECONCILING,
        TRANSFER_HAS_PIECES,
        TRANSFER_EMPTY,
        TRANSFER_WRONG_MODE,
        TRANSFER_LINE_NOT_FOUND,
        SHORTFALL_INVALID_COUNTS,
        SHORTFALL_EMPTY_REQUEST,
        SHORTFALL_EXCEEDS_OUTSTANDING,
        SHORTFALL_RACE_CONFLICT,
        SHORTFALL_SENT_DAMAGED,
        TRANSFER_HAS_OUTSTANDING_PIECES,
        TRANSFER_CLOSE_RACE_CONFLICT,
        TRANSFER_NO_OUTSTANDING_PIECES,
        TRANSFER_TYPE_INVALID,
        TRANSFER_DESTINATION_NOT_FOUND,
        TRANSFER_DESTINATION_IS_FULFILLMENT,
        TRANSFER_NOT_RELOCATE_OUT,
        TRANSFER_SOURCE_REQUIRED,
        TRANSFER_SOURCE_NOT_FOUND,
        TRANSFER_SOURCE_IS_FULFILLMENT,
        TRANSFER_SOURCE_EQUALS_DESTINATION,
        TRANSFER_RETURN_DESTINATION_NOT_FULFILLMENT,
        /** Bazar POS B1: a generic Transfers action on a bazar event's linked transfer. */
        BAZAR_TRANSFER_LOCKED,
        /** Bazar POS B7d: a scan claimed one of a count send's pieces in between — nothing sent, try again. */
        TRANSFER_SEND_CONFLICT
    }

    private final Code       code;
    private final String     messageEn;
    private final String     messageAr;
    private final HttpStatus httpStatus;

    public TransferException(Code code, String messageEn, String messageAr, HttpStatus httpStatus) {
        super(code.name() + ": " + messageEn);
        this.code       = code;
        this.messageEn  = messageEn;
        this.messageAr  = messageAr;
        this.httpStatus = httpStatus;
    }

    public Code       code()       { return code; }
    public String     messageEn()  { return messageEn; }
    public String     messageAr()  { return messageAr; }
    public HttpStatus httpStatus() { return httpStatus; }
}
