package com.traceability.billing;

import com.traceability.security.EncryptionService;
import org.springframework.stereotype.Component;

import java.util.Objects;
import java.util.UUID;

/**
 * Kashier billing — the ONE place {@code billing_payment_methods.card_token_encrypted} and
 * {@code agreement_id_encrypted} are encrypted or decrypted. AES-256-GCM through EncryptionService's AAD overload
 * (the v2 key — no new key), associated data {@code tenant_id|payment_method_id|mode|<field>} with field
 * {@code card_token} or {@code agreement_id}: a ciphertext only opens on the row, mode AND column it was written for
 * (swapping the two columns of one row doesn't decrypt).
 *
 * <p>The token and agreement id come ONLY from Kashier's server-side session lookup; they are never logged, never a
 * job argument and never sent to the browser. This class never logs plaintext. S1: no caller yet except tests.
 */
@Component
public class BillingCardCipher {

    /** Which column a value belongs to — part of the AAD. */
    enum Field {
        CARD_TOKEN("card_token"), AGREEMENT_ID("agreement_id");

        final String label;

        Field(String label) {
            this.label = label;
        }
    }

    private final EncryptionService encryption;

    public BillingCardCipher(EncryptionService encryption) {
        this.encryption = encryption;
    }

    static String aad(UUID tenantId, UUID paymentMethodId, String mode, Field field) {
        Objects.requireNonNull(tenantId, "tenantId");
        Objects.requireNonNull(paymentMethodId, "paymentMethodId");
        Objects.requireNonNull(field, "field");
        if (!"test".equals(mode) && !"live".equals(mode)) {
            throw new IllegalArgumentException("billing mode must be test or live");
        }
        return tenantId + "|" + paymentMethodId + "|" + mode + "|" + field.label;
    }

    public String encryptCardToken(UUID tenantId, UUID paymentMethodId, String mode, String token) {
        return encryption.encrypt(token, aad(tenantId, paymentMethodId, mode, Field.CARD_TOKEN));
    }

    /** @throws IllegalStateException when the ciphertext isn't this row's card token. */
    public String decryptCardToken(UUID tenantId, UUID paymentMethodId, String mode, String encrypted) {
        return encryption.decrypt(encrypted, aad(tenantId, paymentMethodId, mode, Field.CARD_TOKEN));
    }

    public String encryptAgreementId(UUID tenantId, UUID paymentMethodId, String mode, String agreementId) {
        return encryption.encrypt(agreementId, aad(tenantId, paymentMethodId, mode, Field.AGREEMENT_ID));
    }

    /** @throws IllegalStateException when the ciphertext isn't this row's agreement id. */
    public String decryptAgreementId(UUID tenantId, UUID paymentMethodId, String mode, String encrypted) {
        return encryption.decrypt(encrypted, aad(tenantId, paymentMethodId, mode, Field.AGREEMENT_ID));
    }
}
