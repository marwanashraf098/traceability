package com.traceability.integrations.shopify;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;

/**
 * Shopify-native returns S5a — the classified outcome of ONE attempt of a returns write mutation
 * ({@link ShopifyGateway#executeReturnsWriteOnce}). Classified exactly like the transfer-out push (approved
 * 2026-10-09), plus ACCESS_DENIED:
 * <ul>
 *   <li>OK — Shopify answered with the mutation's payload and no userErrors.</li>
 *   <li>DEFINITE — Shopify did NOT apply it: HTTP 4xx, userErrors, top-level errors that are ONLY THROTTLED with no
 *       data, or (R4 fix 1, 2026-12-11) top-level errors that are ALL GraphQL validation errors
 *       ({@link #VALIDATION_CODES}) with no data — the document or its variables failed validation, so nothing ran.
 *       Safe to send again (within the caller's attempt limit).</li>
 *   <li>ACCESS_DENIED — the store hasn't approved write_returns (top-level ACCESS_DENIED, or HTTP 403). Not applied.</li>
 *   <li>AMBIGUOUS — everything else (timeout, connection error, 5xx, any other top-level error, no / unreadable body,
 *       no payload). NEVER sent again automatically.</li>
 * </ul>
 * {@code reason} is short and PII-free (an HTTP status, error / userError codes) — never a message or a body.
 */
public record ReturnsWriteResponse(Kind kind, JsonNode payload, JsonNode response, String reason, List<String> userErrorCodes) {

    public enum Kind { OK, DEFINITE, ACCESS_DENIED, AMBIGUOUS }

    public boolean ok()        { return kind == Kind.OK; }
    public boolean definite()  { return kind == Kind.DEFINITE; }
    public boolean ambiguous() { return kind == Kind.AMBIGUOUS; }
    public boolean denied()    { return kind == Kind.ACCESS_DENIED; }

    /**
     * graphql-ruby's static-validation codes (Shopify answers them before execution, with no {@code data}). Only these
     * make a top-level error DEFINITE; any other / missing code stays AMBIGUOUS.
     */
    public static final java.util.Set<String> VALIDATION_CODES = java.util.Set.of(
        "undefinedField", "undefinedType", "argumentNotAccepted", "missingRequiredArguments",
        "argumentLiteralsIncompatible", "selectionMismatch", "fieldConflict", "variableNotDefined", "variableNotUsed",
        "variableMismatch", "variableRequiresValidType", "undefinedDirective", "directiveCannotBeApplied",
        "missingRequiredInputObjectAttribute", "argumentNotUnique", "variableNotUnique");

    /** True when {@code errors} is a non-empty array and every error's {@code extensions.code} is a validation code. */
    public static boolean allValidationErrors(JsonNode errors) {
        if (errors == null || !errors.isArray() || errors.isEmpty()) return false;
        for (JsonNode e : errors) {
            if (!VALIDATION_CODES.contains(e.path("extensions").path("code").asText(""))) return false;
        }
        return true;
    }

    static ReturnsWriteResponse of(Kind kind, JsonNode payload, JsonNode response, String reason) {
        return new ReturnsWriteResponse(kind, payload, response, reason, List.of());
    }
}
