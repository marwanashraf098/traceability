package com.traceability.billing.kashier;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * THE sanitizer for Kashier responses — every Kashier body goes through it before it is logged, stored, returned or
 * put anywhere near an exception. Works on a deep copy; the input is never changed.
 *
 * <p>Removed at any depth: any field whose name contains {@code apikey} (apiKey, merchantDetails.apiKey, …),
 * {@code token} (cardDataToken, cardToken, ccvToken, token, …) or {@code secret}; the card agreement
 * ({@code agreement}, {@code agreementId}); personal data seen in the 2026-11-30 spike responses — card holder names
 * ({@code cardHolderName}, {@code nameOnCard}, {@code fullName}), any {@code *email*} / {@code *phone*} field and IP
 * addresses ({@code ip}, {@code ipAddress}). Every masked card number ({@code maskedCard}, {@code extendedMaskedCard},
 * {@code card.number} — any value shaped {@code 400000******0002}) keeps its last 4 digits only. The card token and
 * agreement id Traced needs are extracted from the RAW response by {@link KashierClient} before this runs — they
 * never appear in a sanitized tree.
 *
 * <p>Exception messages never carry a body at all (only operation, HTTP status and Kashier's code — see
 * {@link KashierException}).
 */
public final class KashierSanitizer {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private KashierSanitizer() {}

    /** A sanitized deep copy (null → null). */
    public static JsonNode sanitize(JsonNode node) {
        if (node == null) return null;
        JsonNode copy = node.deepCopy();
        clean(copy);
        return copy;
    }

    /** For logs: the sanitized JSON text, or a size-only placeholder when the body isn't JSON (never its text). */
    public static String sanitizedText(byte[] raw) {
        if (raw == null || raw.length == 0) return "<empty body>";
        try {
            return MAPPER.writeValueAsString(sanitize(MAPPER.readTree(raw)));
        } catch (Exception e) {
            return "<non-JSON body, " + raw.length + " bytes>";
        }
    }

    /** True for a field name that must never leave the client. */
    static boolean secretField(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return n.contains("apikey") || n.contains("api_key") || n.contains("token") || n.contains("secret")
                || n.equals("agreement") || n.equals("agreementid")
                || n.equals("cardholdername") || n.equals("nameoncard") || n.equals("fullname")
                || n.contains("email") || n.contains("phone") || n.equals("ip") || n.equals("ipaddress");
    }

    /** A masked card number as Kashier sends it: 4–8 digits, asterisks, 4 digits. */
    private static final java.util.regex.Pattern MASKED_PAN = java.util.regex.Pattern.compile("\\d{4,8}\\*+\\d{4}");

    private static void clean(JsonNode node) {
        if (node instanceof ObjectNode obj) {
            List<String> remove = new ArrayList<>();
            Iterator<Map.Entry<String, JsonNode>> it = obj.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                if (secretField(e.getKey())) remove.add(e.getKey());
            }
            obj.remove(remove);
            List<String> masked = new ArrayList<>();
            obj.fields().forEachRemaining(e -> {
                if (e.getKey().equalsIgnoreCase("maskedCard")
                        || (e.getValue().isTextual() && MASKED_PAN.matcher(e.getValue().asText()).matches())) {
                    masked.add(e.getKey());
                }
            });
            for (String k : masked) obj.put(k, last4(obj.get(k)));
            for (JsonNode child : obj) clean(child);
        } else if (node instanceof ArrayNode arr) {
            for (JsonNode child : arr) clean(child);
        }
    }

    /** "400000******0002" → "****0002"; fewer than 4 digits → "****". */
    static String last4(JsonNode v) {
        String digits = v == null || v.isNull() ? "" : v.asText().replaceAll("[^0-9]", "");
        return digits.length() < 4 ? "****" : "****" + digits.substring(digits.length() - 4);
    }
}
