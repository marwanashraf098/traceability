package com.traceability.inventory;

import org.springframework.http.HttpStatus;

import java.util.List;
import java.util.Map;

/**
 * ClickUp 123ru7v2cc2 — a hand-over refused because the order was edited in Shopify after packing and its box no
 * longer matches ({@link RepackNeeded}). 409, body {code: REPACK_NEEDED, message_en, message_ar, details}
 * (ApiExceptionHandler). Thrown before any write: the self-pickup counter hand-over, and Schedule pickup when every
 * parcel it would book needs a repack (details.skipped names them).
 */
public class RepackNeededException extends RuntimeException {

    public static final String CODE = "REPACK_NEEDED";

    /** The one line the tablet, the phone and the counter show. */
    public static final String MESSAGE_EN = "Order changed in Shopify — unpack and repack, don't hand over.";
    public static final String MESSAGE_AR = "تغيّر الطلب في Shopify — فُكّه وأعد تغليفه، ولا تسلّمه.";

    private final String messageEn;
    private final String messageAr;
    private final List<Map<String, Object>> details;

    public RepackNeededException(String messageEn, String messageAr, List<Map<String, Object>> details) {
        super(CODE + ": " + messageEn);
        this.messageEn = messageEn;
        this.messageAr = messageAr;
        this.details = details;
    }

    public static RepackNeededException handOver() {
        return new RepackNeededException(MESSAGE_EN, MESSAGE_AR, List.of());
    }

    public HttpStatus httpStatus()              { return HttpStatus.CONFLICT; }
    public String messageEn()                   { return messageEn; }
    public String messageAr()                   { return messageAr; }
    public List<Map<String, Object>> details()  { return details; }
}
