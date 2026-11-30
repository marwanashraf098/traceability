package com.traceability.billing;

import com.traceability.security.EncryptionService;
import org.springframework.stereotype.Component;

import java.util.Objects;
import java.util.UUID;

/**
 * Kashier billing — the ONE place {@code billing_payment_methods.card_token_encrypted} and
 * {@code agreement_id_encrypted} are encrypted or decrypted. AES-256-GCM through EncryptionService's AAD overload
 * (the v2 key — no new key), associated data {@code tenant_id|payment_method_id|mode}, so a ciphertext only opens on
 * the row and mode it was written for.
 *
 * <p>The token and agreement id come ONLY from Kashier's server-side session lookup; they are never logged, never a
 * job argument and never sent to the browser. This class never logs plaintext. S1: no caller yet except tests.
 */
@Component
public class BillingCardCipher {

    private final EncryptionService encryption;

    public BillingCardCipher(EncryptionService encryption) {
        this.encryption = encryption;
    }

    static String aad(UUID tenantId, UUID paymentMethodId, String mode) {
        Objects.requireNonNull(tenantId, "tenantId");
        Objects.requireNonNull(paymentMethodId, "paymentMethodId");
        if (!"test".equals(mode) && !"live".equals(mode)) {
            throw new IllegalArgumentException("billing mode must be test or live");
        }
        return tenantId + "|" + paymentMethodId + "|" + mode;
    }

    public String encrypt(UUID tenantId, UUID paymentMethodId, String mode, String plaintext) {
        return encryption.encrypt(plaintext, aad(tenantId, paymentMethodId, mode));
    }

    /** @throws IllegalStateException when the ciphertext wasn't written for this tenant + payment method + mode. */
    public String decrypt(UUID tenantId, UUID paymentMethodId, String mode, String encrypted) {
        return encryption.decrypt(encrypted, aad(tenantId, paymentMethodId, mode));
    }
}
