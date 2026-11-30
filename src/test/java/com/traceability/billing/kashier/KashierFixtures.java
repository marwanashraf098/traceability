package com.traceability.billing.kashier;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.InputStream;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Fixtures recorded in the Kashier test-mode spike (2026-11-30, ~/kashier-spike/runs and /webhooks), scrubbed:
 * every token, agreement id, key, email, phone, card number, holder name and IP replaced by an obvious fake; field
 * names, nesting and types unchanged. Webhook / redirect signatures were recomputed (Python hmac) with {@link #KEY}.
 * Files: src/test/resources/kashier/*.json — {request, httpStatus, body} for API calls, {signature, raw} for webhooks,
 * {params} for the redirect.
 */
final class KashierFixtures {

    /** The key the webhook / redirect fixture signatures were computed with. */
    static final String KEY = "test-payment-api-key-fixture";

    static final List<String> ALL = List.of("session-create-200", "session-create-customer-missing-400",
            "session-payment-paid", "session-payment-failed-save-pending", "pay-contauth-success-200",
            "pay-recurring-missing-days-400", "pay-recurring-failed-order-400", "pay-already-paid-400",
            "pay-replayed-failure-400", "pay-amount-too-small-400", "pay-deleted-token-400", "orders-search-paid",
            "orders-search-failed", "orders-search-partial-match", "orders-search-empty", "refund-no-amount-500",
            "refund-success-200", "delete-token-200");
    static final List<String> WEBHOOKS = List.of("webhook-pay-success", "webhook-pay-failure",
            "webhook-refund-success", "webhook-session-expired");

    private static final ObjectMapper M = new ObjectMapper();

    private KashierFixtures() {}

    static JsonNode load(String name) {
        try (InputStream in = KashierFixtures.class.getResourceAsStream("/kashier/" + name + ".json")) {
            if (in == null) throw new IllegalArgumentException("no fixture " + name);
            return M.readTree(in);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The recorded response body, as JSON text. */
    static String body(String name) {
        try {
            return M.writeValueAsString(load(name).get("body"));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static int status(String name) {
        return load(name).path("httpStatus").asInt();
    }

    /** The request the spike sent (method, path, query, headerNames, body). */
    static JsonNode request(String name) {
        return load(name).path("request");
    }

    /**
     * Every fake secret / personal value in all fixtures: token / agreement-id / apiKey / email / phone / holder-name /
     * IP values, and the unmasked first digits of every masked card number.
     */
    static Set<String> secrets() {
        Set<String> out = new TreeSet<>();
        for (String f : ALL) collect(load(f), null, out);
        for (String w : WEBHOOKS) {
            try {
                collect(M.readTree(load(w).path("raw").asText()), null, out);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
        collect(load("redirect-query"), null, out);
        out.add("400000");
        return out;
    }

    private static void collect(JsonNode n, String parent, Set<String> out) {
        if (n.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> it = n.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                String k = e.getKey();
                JsonNode v = e.getValue();
                if (v.isTextual() && !v.asText().isEmpty() && !k.equals("request") && secretKey(k, parent)) {
                    out.add(v.asText());
                }
                if (!k.equals("request")) collect(v, k, out);
            }
        } else if (n.isArray()) {
            for (JsonNode c : n) collect(c, parent, out);
        }
    }

    private static boolean secretKey(String k, String parent) {
        String l = k.toLowerCase();
        if (l.equals("apikeyname") || l.equals("apikeyid")) return false;   // a key's label / id, not key material
        return l.contains("token") || l.contains("apikey") || l.contains("email") || l.contains("phone")
                || l.equals("cardholdername") || l.equals("nameoncard") || l.equals("ip") || l.equals("ipaddress")
                || (l.equals("id") && "agreement".equals(parent));
    }
}
