package com.traceability.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;

/**
 * AES-256-GCM encryption for secrets persisted to the database (store access tokens,
 * courier API keys, pending-link tokens, refund details). ONE key, ONE format (K3, 2026-11-29):
 *
 *   key    {@code APP_ENCRYPTION_KEY_V2}
 *   value  {@code "v2:" + Base64( IV[12] || ciphertext || GCM-tag[16] )}
 *
 * Only a {@code "v2:"} value decrypts. An unprefixed value — the pre-K2 legacy format, sealed with
 * the publicly known zero key — is refused ("Decryption failed (legacy format no longer
 * supported)"); there is no legacy key any more and no fallback of any kind. The AAD overloads
 * behave the same way.
 *
 * Startup refuses (IllegalStateException) when APP_ENCRYPTION_KEY_V2 is missing / blank, not
 * valid Base64, not exactly 32 bytes, or all zero bytes. The message names the reason, never the
 * value.
 *
 * This class MUST NOT log or return decrypted values, and its exception messages never carry
 * plaintext, ciphertext or key material: no cause is chained (a Base64 / JCA message can quote
 * input bytes) — only the cause's class name is kept. Every failure message starts with
 * "Encryption failed" / "Decryption failed".
 */
@Service
public class EncryptionService {

    private static final Logger log = LoggerFactory.getLogger(EncryptionService.class);

    static final String V2_PREFIX = "v2:";

    private static final int GCM_IV_BYTES  = 12;
    private static final int GCM_TAG_BITS  = 128;
    private static final int GCM_TAG_BYTES = GCM_TAG_BITS / 8;
    private static final int KEY_BYTES     = 32;

    private final SecretKey key;
    private final SecureRandom rng = new SecureRandom();

    public EncryptionService(@Value("${app.encryption-key-v2:}") String base64Key) {
        if (base64Key == null || base64Key.isBlank()) {
            throw new IllegalStateException("APP_ENCRYPTION_KEY_V2 is not set — refusing to start");
        }
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(base64Key.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("APP_ENCRYPTION_KEY_V2 is not valid Base64 — refusing to start");
        }
        if (bytes.length != KEY_BYTES) {
            throw new IllegalStateException(
                "APP_ENCRYPTION_KEY_V2 must decode to exactly 32 bytes (AES-256); got " + bytes.length
                    + " — refusing to start");
        }
        if (allZero(bytes)) {
            throw new IllegalStateException("APP_ENCRYPTION_KEY_V2 is all zero bytes — refusing to start");
        }
        this.key = new SecretKeySpec(bytes, "AES");
        Arrays.fill(bytes, (byte) 0);
        log.info("Encryption key ring: v2 only (legacy format refused), V2 key configured: yes");
    }

    private static boolean allZero(byte[] b) {
        int acc = 0;
        for (byte x : b) acc |= x;
        return acc == 0;
    }

    public String encrypt(String plaintext) {
        return seal(plaintext, null);
    }

    public String decrypt(String encoded) {
        return open(encoded, null);
    }

    /**
     * P2 (V160) — AES-256-GCM with associated data: the ciphertext only decrypts with the SAME
     * {@code aad} (e.g. "tenant_id|request_id"), so one copied onto another row fails. Same stored
     * format as {@link #encrypt(String)}. Used ONLY for return_requests.refund_details_encrypted.
     */
    public String encrypt(String plaintext, String aad) {
        if (aad == null) throw new IllegalStateException("Encryption failed (no aad)");
        return seal(plaintext, aad.getBytes(StandardCharsets.UTF_8));
    }

    /** The {@link #encrypt(String, String)} counterpart; fails (IllegalStateException) when {@code aad} differs. */
    public String decrypt(String encoded, String aad) {
        if (aad == null) throw new IllegalStateException("Decryption failed (no aad)");
        return open(encoded, aad.getBytes(StandardCharsets.UTF_8));
    }

    private String seal(String plaintext, byte[] aad) {
        Objects.requireNonNull(plaintext, "plaintext");
        byte[] iv = new byte[GCM_IV_BYTES];
        rng.nextBytes(iv);
        byte[] ciphertextWithTag;
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, iv));
            if (aad != null) cipher.updateAAD(aad);
            ciphertextWithTag = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException("Encryption failed (" + e.getClass().getSimpleName() + ")");
        }
        byte[] result = new byte[GCM_IV_BYTES + ciphertextWithTag.length];
        System.arraycopy(iv, 0, result, 0, GCM_IV_BYTES);
        System.arraycopy(ciphertextWithTag, 0, result, GCM_IV_BYTES, ciphertextWithTag.length);
        return V2_PREFIX + Base64.getEncoder().encodeToString(result);
    }

    private String open(String encoded, byte[] aad) {
        Objects.requireNonNull(encoded, "encoded");
        if (!encoded.startsWith(V2_PREFIX)) {
            throw new IllegalStateException("Decryption failed (legacy format no longer supported)");
        }
        byte[] data;
        try {
            data = Base64.getDecoder().decode(encoded.substring(V2_PREFIX.length()));
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("Decryption failed (not Base64)");
        }
        if (data.length < GCM_IV_BYTES + GCM_TAG_BYTES) {
            throw new IllegalStateException("Decryption failed (value too short)");
        }
        try {
            byte[] iv         = Arrays.copyOfRange(data, 0, GCM_IV_BYTES);
            byte[] ciphertext = Arrays.copyOfRange(data, GCM_IV_BYTES, data.length);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, iv));
            if (aad != null) cipher.updateAAD(aad);
            return new String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException("Decryption failed (" + e.getClass().getSimpleName() + ")");
        }
    }
}
