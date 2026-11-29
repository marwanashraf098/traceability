package com.traceability.security;

import org.junit.jupiter.api.Test;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * K3 (2026-11-29) — EncryptionService, v2 only, plain JUnit (no Spring, no DB).
 *
 *   g1/g2  golden v2: ciphertexts produced by the K1/K2 key-ring code (origin/main 761d1792, writes = v2,
 *          the test-only V2 key) still decrypt — the format prod holds today
 *   g3     golden LEGACY: ciphertexts produced by the pre-key-ring code with the zero key are REFUSED with
 *          "Decryption failed (legacy format no longer supported)" — with and without AAD; no fallback
 *   r1     round trips with and without AAD; output is "v2:"+Base64(IV‖ct‖tag); fresh IV per call
 *   t1     a tampered v2 value (IV / ciphertext / tag) fails; a legacy ciphertext re-labelled "v2:" fails;
 *          a v2 body with its prefix stripped is refused as legacy
 *   a1     wrong / missing AAD fails
 *   i1     malformed input (not Base64, shorter than IV + tag, unprefixed) fails cleanly as IllegalStateException
 *   s1-s4  each startup refusal (missing / blank, not Base64, not 32 bytes, all zero); s5 a valid key starts
 *   c1     application.yml: no legacy key, no key default, no write-version setting
 *   m1     no plaintext, ciphertext or key material in any exception message, no cause chained
 */
class EncryptionServiceTest {

    static final String ZERO_KEY = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=";
    /** Test-only key (same as src/test/resources/application.properties). */
    static final String V2_KEY = "TdbPDL8k3c7zPbbyWnh/jdjyaBaT8kWNMdh2ICsbC04=";

    // Produced 2026-11-28 by the PRE-key-ring EncryptionService (origin/main d7b23d2a), key = ZERO_KEY.
    static final String GOLDEN_PLAIN = "shpat_golden-legacy-token-ü";
    static final String GOLDEN_CT =
        "dEcxB9GftJcDJBInK8hNy7RHWwjxiRNOPSjCt/MKBAMN041WtaO0D4FF/XedmWvTt2fpFClQETE=";
    static final String GOLDEN_AAD_PLAIN = "{\"iban\":\"EG380019000500000000263180002\"}";
    static final String GOLDEN_AAD =
        "11111111-1111-1111-1111-111111111111|22222222-2222-2222-2222-222222222222";
    static final String GOLDEN_AAD_CT =
        "SRAXLKtY9vYXY11eKwODKhxxuIlmJFkHrCEsDDZM3uJbOBQ2wajQ73D/cHsgvSsSKR/AEegNB9dcJ/VQ3gWADZI1Mx8=";

    // Produced 2026-11-29 by the K1/K2 key-ring EncryptionService (origin/main 761d1792), writes = v2, key = V2_KEY.
    static final String GOLDEN_V2_PLAIN = "shpat_golden-v2-token-ü";
    static final String GOLDEN_V2_CT =
        "v2:RrZw71Tbi4BebDrEmHOdfAIhfiTSeUFt2DQ9jqVSnT+6T4MSnzDeo6rqxpSjVGsi9dvh5w==";
    static final String GOLDEN_V2_AAD_CT =
        "v2:/oQDYG8aIBedCK4iW2Ra16P2G0tcikXn1jf2TFBCOLw2276COYaaO8p5kbLPl4LQaxSn0lTetOPQE1K67W7YFN0m2gI=";

    static final String LEGACY_REFUSED = "Decryption failed (legacy format no longer supported)";

    static EncryptionService svc() { return new EncryptionService(V2_KEY); }

    // ── golden ───────────────────────────────────────────────────────────────────────────────

    @Test
    void g1_goldenV2_fromKeyRingCode_decrypts() {
        assertThat(svc().decrypt(GOLDEN_V2_CT)).isEqualTo(GOLDEN_V2_PLAIN);
    }

    @Test
    void g2_goldenV2Aad_fromKeyRingCode_decrypts() {
        assertThat(svc().decrypt(GOLDEN_V2_AAD_CT, GOLDEN_AAD)).isEqualTo(GOLDEN_AAD_PLAIN);
        assertThatThrownBy(() -> svc().decrypt(GOLDEN_V2_AAD_CT, GOLDEN_AAD + "x"))
            .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void g3_goldenLegacy_isRefused_withAndWithoutAad() {
        EncryptionService e = svc();
        assertThatThrownBy(() -> e.decrypt(GOLDEN_CT))
            .isInstanceOf(IllegalStateException.class).hasMessage(LEGACY_REFUSED);
        assertThatThrownBy(() -> e.decrypt(GOLDEN_AAD_CT, GOLDEN_AAD))
            .isInstanceOf(IllegalStateException.class).hasMessage(LEGACY_REFUSED);
        // a legacy value made right now by the old algorithm is refused too
        PreKeyRingAlgorithm old = new PreKeyRingAlgorithm(ZERO_KEY);
        assertThatThrownBy(() -> e.decrypt(old.encrypt("x-123")))
            .isInstanceOf(IllegalStateException.class).hasMessage(LEGACY_REFUSED);
        assertThatThrownBy(() -> e.decrypt(old.encrypt("y", "a|b"), "a|b"))
            .isInstanceOf(IllegalStateException.class).hasMessage(LEGACY_REFUSED);
    }

    // ── round trips ────────────────────────────────────────────────────────────────────────

    @Test
    void r1_roundTrips_withAndWithoutAad_prefixed_andNotLegacyReadable() {
        EncryptionService e = svc();
        PreKeyRingAlgorithm old = new PreKeyRingAlgorithm(ZERO_KEY);
        for (String p : List.of("", "a", GOLDEN_PLAIN, "x".repeat(5000))) {
            String ct = e.encrypt(p);
            assertThat(ct).startsWith("v2:");
            assertThat(Base64.getDecoder().decode(ct.substring(3)))
                .hasSize(12 + p.getBytes(StandardCharsets.UTF_8).length + 16);
            assertThat(e.decrypt(ct)).isEqualTo(p);
            String ctAad = e.encrypt(p, "t|r");
            assertThat(ctAad).startsWith("v2:");
            assertThat(e.decrypt(ctAad, "t|r")).isEqualTo(p);
            // the zero key can't open the body of a v2 value
            assertThatThrownBy(() -> old.decrypt(ct.substring(3))).isInstanceOf(IllegalStateException.class);
        }
        assertThat(e.encrypt("same")).isNotEqualTo(e.encrypt("same"));   // fresh IV per call
        // another instance with the same key opens it (no per-instance state)
        assertThat(svc().decrypt(e.encrypt("cross"))).isEqualTo("cross");
    }

    // ── tampering ──────────────────────────────────────────────────────────────────────────

    @Test
    void t1_tamperedV2_fails_relabelledLegacy_fails_strippedPrefix_refused() {
        EncryptionService e = svc();
        String ct = e.encrypt("secret-token");
        byte[] raw = Base64.getDecoder().decode(ct.substring(3));
        for (int i : new int[] {0, 12, raw.length - 1}) {      // IV, ciphertext, tag
            byte[] t = raw.clone();
            t[i] ^= 0x01;
            String tampered = "v2:" + Base64.getEncoder().encodeToString(t);
            assertThatThrownBy(() -> e.decrypt(tampered)).isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("Decryption failed");
        }
        // A zero-key ciphertext re-labelled "v2:" must NOT open.
        assertThatThrownBy(() -> e.decrypt("v2:" + GOLDEN_CT)).isInstanceOf(IllegalStateException.class)
            .hasMessageStartingWith("Decryption failed");
        // A v2 body with the prefix stripped is an unprefixed value → refused as legacy.
        assertThatThrownBy(() -> e.decrypt(ct.substring(3))).isInstanceOf(IllegalStateException.class)
            .hasMessage(LEGACY_REFUSED);
        // A different key can't open it.
        String otherKey = Base64.getEncoder().encodeToString(filled((byte) 7));
        assertThatThrownBy(() -> new EncryptionService(otherKey).decrypt(ct)).isInstanceOf(IllegalStateException.class);
    }

    // ── AAD ────────────────────────────────────────────────────────────────────────────────

    @Test
    void a1_wrongAad_fails() {
        EncryptionService e = svc();
        String ct = e.encrypt("details", "t1|r1");
        assertThat(e.decrypt(ct, "t1|r1")).isEqualTo("details");
        assertThatThrownBy(() -> e.decrypt(ct, "t1|r2")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> e.decrypt(ct)).isInstanceOf(IllegalStateException.class);
        String noAad = e.encrypt("details");
        assertThatThrownBy(() -> e.decrypt(noAad, "t1|r1")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> e.decrypt(ct, null)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> e.encrypt("p", null)).isInstanceOf(IllegalStateException.class);
    }

    // ── malformed input ────────────────────────────────────────────────────────────────────

    @Test
    void i1_malformedInput_failsCleanly() {
        EncryptionService e = svc();
        String b27 = Base64.getEncoder().encodeToString(new byte[27]);   // < IV(12) + tag(16)
        for (String bad : List.of("", "AAAA", b27, "v2:", "v2:AAAA", "v2:" + b27, "not base64!", "v2:%%%%", "V2:" + b27)) {
            Throwable t = catchThrowable(() -> e.decrypt(bad));
            assertThat(t).as(bad).isInstanceOf(IllegalStateException.class);
            assertThat(t.getMessage()).startsWith("Decryption failed");
            Throwable ta = catchThrowable(() -> e.decrypt(bad, "t|r"));
            assertThat(ta).as(bad).isInstanceOf(IllegalStateException.class);
        }
        // exactly IV + tag (empty plaintext) is a valid value
        assertThat(e.decrypt(e.encrypt(""))).isEmpty();
    }

    // ── startup refusals ───────────────────────────────────────────────────────────────────

    @Test
    void s1_missingKey_refuses() {
        for (String missing : new String[] {null, "", "   "}) {
            assertThatThrownBy(() -> new EncryptionService(missing))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("APP_ENCRYPTION_KEY_V2 is not set — refusing to start");
        }
    }

    @Test
    void s2_notBase64_refuses() {
        assertThatThrownBy(() -> new EncryptionService("not*base64*at*all"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("APP_ENCRYPTION_KEY_V2 is not valid Base64 — refusing to start");
    }

    @Test
    void s3_wrongLength_refuses() {
        for (int n : new int[] {1, 16, 31, 33, 64}) {
            String k = Base64.getEncoder().encodeToString(Arrays.copyOf(filled((byte) 9), n));
            assertThatThrownBy(() -> new EncryptionService(k))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("exactly 32 bytes").hasMessageContaining("got " + n);
        }
    }

    @Test
    void s4_allZero_refuses_theOldDefaultIncluded() {
        assertThatThrownBy(() -> new EncryptionService(ZERO_KEY))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("APP_ENCRYPTION_KEY_V2 is all zero bytes — refusing to start");
    }

    @Test
    void s5_validKey_starts_surroundingWhitespaceTolerated() {
        assertThat(new EncryptionService(V2_KEY).decrypt(GOLDEN_V2_CT)).isEqualTo(GOLDEN_V2_PLAIN);
        assertThat(new EncryptionService(" " + V2_KEY + "\n").decrypt(GOLDEN_V2_CT)).isEqualTo(GOLDEN_V2_PLAIN);
    }

    @Test
    void c1_applicationYml_hasNoLegacyKey_noKeyDefault_noWriteVersion() throws Exception {
        String yml;
        try (var in = EncryptionServiceTest.class.getClassLoader().getResourceAsStream("application.yml")) {
            assertThat(in).isNotNull();
            yml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertThat(yml).contains("encryption-key-v2: ${APP_ENCRYPTION_KEY_V2:}\n");   // no key value default
        assertThat(yml).doesNotContain("encryption-key:").doesNotContain("encryption-write-version")
            .doesNotContain("APP_ENCRYPTION_KEY:").doesNotContain("APP_ENCRYPTION_WRITE_VERSION");
    }

    // ── messages ───────────────────────────────────────────────────────────────────────────

    @Test
    void m1_exceptionMessages_carryNoPlaintextCiphertextOrKey_andNoCause() {
        String plain = "PLAINTEXT-SENTINEL-4242";
        EncryptionService e = svc();
        String ct = e.encrypt(plain, "t|r");
        byte[] raw = Base64.getDecoder().decode(ct.substring(3));
        raw[20] ^= 0x01;
        String tampered = "v2:" + Base64.getEncoder().encodeToString(raw);
        String key7 = Base64.getEncoder().encodeToString(filled((byte) 7));

        List<Supplier<Throwable>> failures = List.of(
            () -> catchThrowable(() -> e.decrypt(ct, "t|WRONG")),
            () -> catchThrowable(() -> e.decrypt(tampered, "t|r")),
            () -> catchThrowable(() -> e.decrypt(ct)),
            () -> catchThrowable(() -> new EncryptionService(key7).decrypt(ct, "t|r")),
            () -> catchThrowable(() -> e.decrypt("v2:" + GOLDEN_CT)),
            () -> catchThrowable(() -> e.decrypt(GOLDEN_CT)),
            () -> catchThrowable(() -> e.decrypt(GOLDEN_AAD_CT, GOLDEN_AAD)),
            () -> catchThrowable(() -> e.decrypt("v2:%%" + ct.substring(5))),
            () -> catchThrowable(() -> e.decrypt(ct.substring(3, 20))),
            () -> catchThrowable(() -> new EncryptionService(key7.substring(0, 40) + "*=")),
            () -> catchThrowable(() -> new EncryptionService(key7.substring(0, 24))),
            () -> catchThrowable(() -> new EncryptionService(ZERO_KEY)));

        for (Supplier<Throwable> f : failures) {
            Throwable t = f.get();
            assertThat(t).isInstanceOf(IllegalStateException.class);
            assertThat(t.getCause()).as(t.getMessage()).isNull();
            String msg = t.getMessage();
            assertThat(msg).doesNotContain(plain).doesNotContain(ct).doesNotContain(ct.substring(3, 15))
                .doesNotContain(tampered.substring(3, 15)).doesNotContain(GOLDEN_CT.substring(0, 12))
                .doesNotContain(GOLDEN_AAD_CT.substring(0, 12))
                .doesNotContain(V2_KEY.substring(0, 12)).doesNotContain(key7.substring(0, 12))
                .doesNotContain(ZERO_KEY.substring(0, 12));
            assertThat(t.toString()).doesNotContain(plain);
        }
    }

    // ── helpers ────────────────────────────────────────────────────────────────────────────

    private static byte[] filled(byte b) {
        byte[] k = new byte[32];
        Arrays.fill(k, b);
        return k;
    }

    /**
     * VERBATIM copy of the encrypt / decrypt bodies of the pre-key-ring EncryptionService
     * (origin/main d7b23d2a, src/main/java/com/traceability/security/EncryptionService.java:44-108),
     * Spring annotations removed. Do not "fix" it — it is the compatibility reference.
     */
    static final class PreKeyRingAlgorithm {
        private static final int GCM_IV_BYTES  = 12;
        private static final int GCM_TAG_BITS  = 128;

        private final SecretKey key;
        private final SecureRandom rng = new SecureRandom();

        PreKeyRingAlgorithm(String base64Key) {
            byte[] keyBytes = Base64.getDecoder().decode(base64Key);
            if (keyBytes.length != 32) {
                throw new IllegalStateException(
                    "APP_ENCRYPTION_KEY must decode to exactly 32 bytes (AES-256); got " + keyBytes.length);
            }
            this.key = new SecretKeySpec(keyBytes, "AES");
        }

        public String encrypt(String plaintext) {
            byte[] iv = new byte[GCM_IV_BYTES];
            rng.nextBytes(iv);
            try {
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, iv));
                byte[] ciphertextWithTag = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
                byte[] result = new byte[GCM_IV_BYTES + ciphertextWithTag.length];
                System.arraycopy(iv, 0, result, 0, GCM_IV_BYTES);
                System.arraycopy(ciphertextWithTag, 0, result, GCM_IV_BYTES, ciphertextWithTag.length);
                return Base64.getEncoder().encodeToString(result);
            } catch (Exception e) {
                throw new IllegalStateException("Encryption failed", e);
            }
        }

        public String decrypt(String encoded) {
            byte[] data = Base64.getDecoder().decode(encoded);
            byte[] iv         = Arrays.copyOfRange(data, 0, GCM_IV_BYTES);
            byte[] ciphertext = Arrays.copyOfRange(data, GCM_IV_BYTES, data.length);
            try {
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, iv));
                return new String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8);
            } catch (Exception e) {
                throw new IllegalStateException("Decryption failed", e);
            }
        }

        public String encrypt(String plaintext, String aad) {
            byte[] iv = new byte[GCM_IV_BYTES];
            rng.nextBytes(iv);
            try {
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, iv));
                cipher.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
                byte[] ciphertextWithTag = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
                byte[] result = new byte[GCM_IV_BYTES + ciphertextWithTag.length];
                System.arraycopy(iv, 0, result, 0, GCM_IV_BYTES);
                System.arraycopy(ciphertextWithTag, 0, result, GCM_IV_BYTES, ciphertextWithTag.length);
                return Base64.getEncoder().encodeToString(result);
            } catch (Exception e) {
                throw new IllegalStateException("Encryption failed", e);
            }
        }

        public String decrypt(String encoded, String aad) {
            byte[] data = Base64.getDecoder().decode(encoded);
            byte[] iv         = Arrays.copyOfRange(data, 0, GCM_IV_BYTES);
            byte[] ciphertext = Arrays.copyOfRange(data, GCM_IV_BYTES, data.length);
            try {
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, iv));
                cipher.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
                return new String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8);
            } catch (Exception e) {
                throw new IllegalStateException("Decryption failed", e);
            }
        }
    }
}
