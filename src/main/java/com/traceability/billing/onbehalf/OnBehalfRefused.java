package com.traceability.billing.onbehalf;

/**
 * Super admin A5b — a billing action on the merchant's behalf can't be done in the subscription's current state (or a
 * billing switch makes it a no-op). {@code code} is stable (shown and audited); {@code message} is the founder-facing
 * reason. Thrown before anything is written; inside an apply it rolls the transaction back.
 */
public class OnBehalfRefused extends RuntimeException {

    private final String code;

    public OnBehalfRefused(String code, String message) {
        super(message);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
