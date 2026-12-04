package com.traceability.admin;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * Opaque random tokens (sessions, enrollment links) and their stored hash: HMAC-SHA256 keyed with
 * {@code ADMIN_SESSION_PEPPER}, with a purpose prefix so a session token can never be presented as an enrollment token
 * (or the reverse). Only the hash is stored; the token is only in the cookie / the printed link.
 */
public final class AdminTokens {

    public static final String SESSION = "session:";
    public static final String ENROLLMENT = "enroll:";

    private static final SecureRandom RANDOM = new SecureRandom();

    private AdminTokens() {}

    /** 32 random bytes, base64url without padding (43 chars). */
    public static String newToken() {
        byte[] b = new byte[32];
        RANDOM.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    public static byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        RANDOM.nextBytes(b);
        return b;
    }

    public static byte[] hash(String pepper, String purpose, String token) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(pepper.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal((purpose + token).getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    /** A token of the expected shape only (rejects anything else before any hashing / DB work). */
    public static boolean wellFormed(String token) {
        return token != null && token.matches("[A-Za-z0-9_-]{43}");
    }
}
