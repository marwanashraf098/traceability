package com.traceability.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Test-only software passkey (ES256, attestation "none", user verified). Answers the server's
 * {@code navigator.credentials.create / get} options JSON exactly like a browser's {@code PublicKeyCredential.toJSON()}.
 * {@code origin} is what the "browser" puts in clientDataJSON (a wrong origin must be refused by the server).
 */
final class SoftAuthenticator {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Base64.Encoder B64U = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64D = Base64.getUrlDecoder();

    final byte[] credentialId;
    private final KeyPair keys;
    private byte[] userHandle;
    private int counter;
    boolean userVerified = true;

    SoftAuthenticator() {
        try {
            KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
            g.initialize(new ECGenParameterSpec("secp256r1"));
            keys = g.generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        credentialId = AdminTokens.randomBytes(32);
    }

    String create(String optionsJson, String origin) throws Exception {
        JsonNode pk = JSON.readTree(optionsJson).get("publicKey");
        String rpId = pk.get("rp").get("id").asText();
        userHandle = B64D.decode(pk.get("user").get("id").asText());
        byte[] clientData = clientData("webauthn.create", pk.get("challenge").asText(), origin);

        ByteArrayOutputStream ad = new ByteArrayOutputStream();
        ad.write(sha256(rpId.getBytes(StandardCharsets.UTF_8)));
        ad.write(flags() | 0x40);                          // + AT
        ad.write(ByteBuffer.allocate(4).putInt(counter).array());
        ad.write(new byte[16]);                            // AAGUID
        ad.write(ByteBuffer.allocate(2).putShort((short) credentialId.length).array());
        ad.write(credentialId);
        ad.write(coseKey());

        Map<Object, Object> att = new LinkedHashMap<>();
        att.put("fmt", "none");
        att.put("attStmt", new LinkedHashMap<>());
        att.put("authData", ad.toByteArray());

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("clientDataJSON", B64U.encodeToString(clientData));
        resp.put("attestationObject", B64U.encodeToString(Cbor.encode(att)));
        resp.put("transports", new String[] {"usb"});
        return credential(resp);
    }

    String get(String optionsJson, String origin) throws Exception {
        JsonNode pk = JSON.readTree(optionsJson).get("publicKey");
        String rpId = pk.get("rpId").asText();
        byte[] clientData = clientData("webauthn.get", pk.get("challenge").asText(), origin);
        counter++;
        ByteArrayOutputStream ad = new ByteArrayOutputStream();
        ad.write(sha256(rpId.getBytes(StandardCharsets.UTF_8)));
        ad.write(flags());
        ad.write(ByteBuffer.allocate(4).putInt(counter).array());
        byte[] authData = ad.toByteArray();

        Signature sig = Signature.getInstance("SHA256withECDSA");
        sig.initSign(keys.getPrivate());
        sig.update(authData);
        sig.update(sha256(clientData));

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("clientDataJSON", B64U.encodeToString(clientData));
        resp.put("authenticatorData", B64U.encodeToString(authData));
        resp.put("signature", B64U.encodeToString(sig.sign()));
        resp.put("userHandle", B64U.encodeToString(userHandle));
        return credential(resp);
    }

    private int flags() {
        return 0x01 | (userVerified ? 0x04 : 0);           // UP (+ UV)
    }

    private String credential(Map<String, Object> response) throws Exception {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("id", B64U.encodeToString(credentialId));
        c.put("rawId", B64U.encodeToString(credentialId));
        c.put("type", "public-key");
        c.put("response", response);
        c.put("clientExtensionResults", new LinkedHashMap<>());
        return JSON.writeValueAsString(c);
    }

    private static byte[] clientData(String type, String challenge, String origin) throws Exception {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", type);
        m.put("challenge", challenge);
        m.put("origin", origin);
        m.put("crossOrigin", false);
        return JSON.writeValueAsBytes(m);
    }

    private byte[] coseKey() {
        ECPublicKey pub = (ECPublicKey) keys.getPublic();
        Map<Object, Object> k = new LinkedHashMap<>();
        k.put(1, 2);      // kty EC2
        k.put(3, -7);     // alg ES256
        k.put(-1, 1);     // crv P-256
        k.put(-2, fixed32(pub.getW().getAffineX()));
        k.put(-3, fixed32(pub.getW().getAffineY()));
        return Cbor.encode(k);
    }

    private static byte[] fixed32(BigInteger v) {
        byte[] b = v.toByteArray();
        byte[] out = new byte[32];
        int len = Math.min(b.length, 32);
        System.arraycopy(b, b.length - len, out, 32 - len, len);
        return out;
    }

    private static byte[] sha256(byte[] b) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(b);
    }

    /** The CBOR subset WebAuthn needs: ints, byte / text strings, maps (definite lengths). */
    static final class Cbor {
        static byte[] encode(Object o) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            write(out, o);
            return out.toByteArray();
        }

        private static void write(ByteArrayOutputStream out, Object o) {
            if (o instanceof Integer i) {
                if (i >= 0) head(out, 0, i);
                else head(out, 1, -1L - i);
            } else if (o instanceof byte[] b) {
                head(out, 2, b.length);
                out.writeBytes(b);
            } else if (o instanceof String s) {
                byte[] b = s.getBytes(StandardCharsets.UTF_8);
                head(out, 3, b.length);
                out.writeBytes(b);
            } else if (o instanceof Map<?, ?> m) {
                head(out, 5, m.size());
                for (Map.Entry<?, ?> e : m.entrySet()) {
                    write(out, e.getKey());
                    write(out, e.getValue());
                }
            } else {
                throw new IllegalArgumentException(String.valueOf(o));
            }
        }

        private static void head(ByteArrayOutputStream out, int major, long len) {
            int m = major << 5;
            if (len < 24) out.write(m | (int) len);
            else if (len < 256) { out.write(m | 24); out.write((int) len); }
            else { out.write(m | 25); out.write((int) (len >> 8)); out.write((int) len & 0xff); }
        }
    }
}
