package com.traceability.billing.kashier;

/**
 * A Kashier call that didn't give an answer the caller can use. The message is ONLY the operation, the HTTP status
 * and Kashier's code — never a response body, a URL with a token in it, a key or an amount.
 */
public class KashierException extends RuntimeException {

    /** NOT_SENT = the connection was never made (nothing reached Kashier); REJECTED = a definite refusal (4xx);
     *  AMBIGUOUS = it may have reached Kashier (timeout, 5xx, unreadable answer). */
    public enum Kind { NOT_SENT, REJECTED, AMBIGUOUS }

    private final String operation;
    private final Kind kind;
    private final int httpStatus;
    private final String kashierCode;

    public KashierException(String operation, Kind kind, int httpStatus, String kashierCode) {
        super("Kashier " + operation + " " + kind + " (HTTP " + (httpStatus == 0 ? "none" : httpStatus)
                + (kashierCode == null ? "" : ", code " + kashierCode) + ")");
        this.operation = operation;
        this.kind = kind;
        this.httpStatus = httpStatus;
        this.kashierCode = kashierCode;
    }

    public String operation() { return operation; }
    public Kind kind() { return kind; }
    public int httpStatus() { return httpStatus; }
    public String kashierCode() { return kashierCode; }
}
