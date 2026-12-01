package com.traceability.billing.kashier;

import java.nio.ByteBuffer;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * THE format of a Kashier {@code merchantOrderId} (one per charge ATTEMPT, from S4 on):
 * {@code "trc-" + base32(tenantId) + "-" + base32(attemptId)} — RFC 4648 base32, lowercase, no padding, 26 characters
 * each, 57 in all (≤ 64). URL-safe and case-free on purpose: Kashier's order search is case-insensitive, so two
 * references must never differ only in case.
 *
 * <p>The tenant id is visible to Kashier (approved 2026-12-01): it is how a webhook finds its tenant without a new
 * SECURITY DEFINER hatch. {@link #parse} accepts only exactly this shape — anything else (a spike reference, a
 * truncated or altered one, upper case) is empty.
 */
public final class MerchantOrderIds {

    public static final String PREFIX = "trc-";
    private static final String ALPHABET = "abcdefghijklmnopqrstuvwxyz234567";
    private static final int PART = 26;   // ceil(128 / 5)
    private static final Pattern SHAPE = Pattern.compile("trc-[a-z2-7]{26}-[a-z2-7]{26}");

    /** Parsed reference. */
    public record Ref(UUID tenantId, UUID attemptId) {}

    private MerchantOrderIds() {}

    public static String generate(UUID tenantId, UUID attemptId) {
        if (tenantId == null || attemptId == null) throw new IllegalArgumentException("tenantId and attemptId required");
        return PREFIX + encode(tenantId) + "-" + encode(attemptId);
    }

    public static Optional<Ref> parse(String ref) {
        if (ref == null || !SHAPE.matcher(ref).matches()) return Optional.empty();
        UUID tenant = decode(ref.substring(4, 4 + PART));
        UUID attempt = decode(ref.substring(5 + PART));
        if (tenant == null || attempt == null) return Optional.empty();
        return Optional.of(new Ref(tenant, attempt));
    }

    /** RFC 4648 base32 of the 16 bytes, lowercase, no padding — 26 characters. Shared with {@link CustomerReferences}. */
    static String encode(UUID id) {
        byte[] b = ByteBuffer.allocate(16).putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits())
                .array();
        StringBuilder out = new StringBuilder(PART);
        int buffer = 0;
        int bits = 0;
        for (byte x : b) {
            buffer = (buffer << 8) | (x & 0xff);
            bits += 8;
            while (bits >= 5) {
                out.append(ALPHABET.charAt((buffer >> (bits - 5)) & 31));
                bits -= 5;
            }
        }
        if (bits > 0) out.append(ALPHABET.charAt((buffer << (5 - bits)) & 31));
        return out.toString();
    }

    /** Null when the 26 characters don't decode to exactly 16 bytes with zero pad bits (a non-canonical form). */
    private static UUID decode(String s) {
        byte[] out = new byte[16];
        int buffer = 0;
        int bits = 0;
        int n = 0;
        for (int i = 0; i < s.length(); i++) {
            buffer = (buffer << 5) | ALPHABET.indexOf(s.charAt(i));
            bits += 5;
            if (bits >= 8) {
                if (n == 16) return null;
                out[n++] = (byte) ((buffer >> (bits - 8)) & 0xff);
                bits -= 8;
            }
        }
        if (n != 16 || (buffer & ((1 << bits) - 1)) != 0) return null;
        ByteBuffer bb = ByteBuffer.wrap(out);
        return new UUID(bb.getLong(), bb.getLong());
    }
}
