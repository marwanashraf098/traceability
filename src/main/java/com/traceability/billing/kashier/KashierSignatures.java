package com.traceability.billing.kashier;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Kashier hashes and signatures — pure functions. All are HMAC-SHA256, lowercase hex, keyed with the
 * <b>Payment API Key</b> (never the secret key). Every comparison is constant-time ({@link MessageDigest#isEqual});
 * {@code KashierSignaturesTest} scans this file for any other comparison.
 *
 * <ul>
 *   <li>Order hash (the {@code Kashier-Hash} header / session hash): {@code /?payment={mid}.{ref}.{amount}.{currency}}
 *       — with {@code .{customerReference}} appended ONLY when a token / save-card / agreement is involved.</li>
 *   <li>Token hash: {@code /?tokenization={mid}.{customerReference}}.</li>
 *   <li>Webhook: {@code data.signatureKeys} sorted, {@code k=URLencode(v)} (RFC 3986, space = %20) joined by
 *       {@code &}, against the {@code x-kashier-signature} header. Missing / empty keys or header → INVALID. Only the
 *       signed values can be read from the result.</li>
 *   <li>Redirect: fixed order paymentStatus, cardDataToken, maskedCard, merchantOrderId, orderId, cardBrand,
 *       orderReference, transactionId, amount, currency; raw values; the literal {@code null} for an absent one.</li>
 * </ul>
 * Kashier's {@code session_expired} webhook carries a signature that doesn't verify (spike 2026-11-30): it simply
 * comes back INVALID like any other bad signature — no special case.
 */
public final class KashierSignatures {

    private KashierSignatures() {}

    /** The redirect's signed parameters, in Kashier's fixed order. */
    public static final List<String> REDIRECT_FIELDS = List.of("paymentStatus", "cardDataToken", "maskedCard",
            "merchantOrderId", "orderId", "cardBrand", "orderReference", "transactionId", "amount", "currency");

    /** Numbers keep their exact text (BigDecimal) so the signed string matches what Kashier signed. */
    private static final ObjectMapper WEBHOOK_MAPPER = new ObjectMapper()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

    // ── order / token hash ───────────────────────────────────────────────────────

    /** Order hash without a customer reference (no token, no save-card, no agreement). */
    public static String orderHash(String paymentApiKey, String merchantId, String reference,
                                   KashierAmount amount, String currency) {
        return hmacHex(paymentApiKey, orderPath(merchantId, reference, amount.toMajor(), currency, null));
    }

    /** Order hash WITH the customer reference — required whenever a token, save-card or agreement is involved. */
    public static String orderHashWithCustomer(String paymentApiKey, String merchantId, String reference,
                                               KashierAmount amount, String currency, String customerReference) {
        if (customerReference == null || customerReference.isBlank()) {
            throw new IllegalArgumentException("customerReference is required for a token / agreement order hash");
        }
        return hmacHex(paymentApiKey, orderPath(merchantId, reference, amount.toMajor(), currency, customerReference));
    }

    /** The signed string; {@code amountMajor} as Kashier gets it ("999.00"). Package-private for the doc example. */
    static String orderPath(String merchantId, String reference, String amountMajor, String currency,
                            String customerReference) {
        String path = "/?payment=" + merchantId + "." + reference + "." + amountMajor + "." + currency;
        return customerReference == null ? path : path + "." + customerReference;
    }

    /** {@code /?tokenization={mid}.{customerReference}}. */
    public static String tokenHash(String paymentApiKey, String merchantId, String customerReference) {
        return hmacHex(paymentApiKey, "/?tokenization=" + merchantId + "." + customerReference);
    }

    // ── webhook ──────────────────────────────────────────────────────────────────

    /** The outcome of a webhook check. Only the signed values of {@code data} are exposed. */
    public static final class WebhookVerification {
        private static final WebhookVerification INVALID = new WebhookVerification(false, Map.of());
        private final boolean valid;
        private final Map<String, String> signed;

        private WebhookVerification(boolean valid, Map<String, String> signed) {
            this.valid = valid;
            this.signed = signed;
        }

        public boolean valid() { return valid; }

        /** The signed keys (empty when INVALID). */
        public Set<String> signedKeys() { return Collections.unmodifiableSet(signed.keySet()); }

        /**
         * A value of {@code data} that the signature covers. A key not in {@code signatureKeys} (or any key on an
         * INVALID result) is refused — an unsigned value must never be read.
         */
        public String signed(String key) {
            if (!valid) throw new IllegalStateException("webhook signature is not valid");
            if (!signed.containsKey(key)) throw new IllegalArgumentException("'" + key + "' is not signed by Kashier");
            return signed.get(key);
        }

        @Override
        public String toString() {
            return "WebhookVerification[valid=" + valid + ", keys=" + signed.keySet() + "]";
        }
    }

    /**
     * Verifies a raw webhook body against the {@code x-kashier-signature} header. INVALID when the body is
     * unreadable, {@code data.signatureKeys} is missing / empty / not all strings, a signed value is an object or
     * array (can't be reproduced), the header is missing, or the HMAC differs.
     */
    public static WebhookVerification verifyWebhook(String paymentApiKey, String rawBody, String signatureHeader) {
        if (rawBody == null || signatureHeader == null || signatureHeader.isBlank()) return WebhookVerification.INVALID;
        JsonNode data;
        try {
            data = WEBHOOK_MAPPER.readTree(rawBody).path("data");
        } catch (Exception e) {
            return WebhookVerification.INVALID;
        }
        JsonNode keysNode = data.path("signatureKeys");
        if (!keysNode.isArray() || keysNode.isEmpty()) return WebhookVerification.INVALID;
        TreeSet<String> keys = new TreeSet<>();
        for (JsonNode k : keysNode) {
            if (!k.isTextual() || k.asText().isEmpty()) return WebhookVerification.INVALID;
            keys.add(k.asText());
        }
        List<String> parts = new ArrayList<>();
        Map<String, String> signed = new LinkedHashMap<>();
        for (String key : keys) {
            JsonNode v = data.get(key);
            if (v == null) continue;                 // absent: Kashier's pick() leaves it out
            if (v.isContainerNode()) return WebhookVerification.INVALID;
            if (v.isNull()) {                        // query-string: a null value is the bare key
                parts.add(rfc3986(key));
                signed.put(key, null);
                continue;
            }
            String s = scalar(v);
            parts.add(rfc3986(key) + "=" + rfc3986(s));
            signed.put(key, s);
        }
        String expected = hmacHex(paymentApiKey, String.join("&", parts));
        return constantTimeHexEquals(expected, signatureHeader)
                ? new WebhookVerification(true, Collections.unmodifiableMap(signed))
                : WebhookVerification.INVALID;
    }

    /** JS's String(value): numbers without trailing zeros ("1", "99.5"), booleans as words, text as is. */
    private static String scalar(JsonNode v) {
        if (v.isNumber()) {
            BigDecimal d = v.decimalValue().stripTrailingZeros();
            return d.signum() == 0 ? "0" : d.toPlainString();
        }
        return v.asText();
    }

    /** RFC 3986 encoding as query-string's strict mode: everything but A–Z a–z 0–9 - _ . ~ (space → %20). */
    static String rfc3986(String s) {
        StringBuilder out = new StringBuilder();
        for (byte b : s.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '_' || c == '.' || c == '~') {
                out.append((char) c);
            } else {
                out.append('%').append(Character.toUpperCase(Character.forDigit(c >> 4, 16)))
                        .append(Character.toUpperCase(Character.forDigit(c & 0xf, 16)));
            }
        }
        return out.toString();
    }

    // ── redirect ─────────────────────────────────────────────────────────────────

    /**
     * Verifies the merchantRedirect query: {@code params} are the received (decoded) query values; the
     * {@code signature} parameter is compared constant-time. Absent fields are signed as the literal "null".
     */
    public static boolean verifyRedirect(String paymentApiKey, Map<String, String> params) {
        if (params == null) return false;
        String provided = params.get("signature");
        if (provided == null || provided.isBlank()) return false;
        return constantTimeHexEquals(hmacHex(paymentApiKey, redirectPayload(params)), provided);
    }

    static String redirectPayload(Map<String, String> params) {
        List<String> parts = new ArrayList<>(REDIRECT_FIELDS.size());
        for (String f : REDIRECT_FIELDS) {
            String v = params.get(f);
            parts.add(f + "=" + (v == null ? "null" : v));
        }
        return String.join("&", parts);
    }

    // ── primitives ───────────────────────────────────────────────────────────────

    static String hmacHex(String key, String message) {
        if (key == null || key.isEmpty()) throw new IllegalArgumentException("Kashier Payment API Key is not set");
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(message.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    /** Constant-time; the provided value is trimmed and lower-cased first (hex). */
    static boolean constantTimeHexEquals(String expectedHex, String provided) {
        if (provided == null) return false;
        byte[] a = expectedHex.getBytes(StandardCharsets.US_ASCII);
        byte[] b = provided.trim().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.US_ASCII);
        return MessageDigest.isEqual(a, b);
    }
}
