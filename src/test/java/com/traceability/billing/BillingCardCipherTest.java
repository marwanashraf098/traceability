package com.traceability.billing;

import com.traceability.security.EncryptionService;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BillingCardCipherTest {

    // test-only key (EncryptionServiceTest's V2 golden key), never a real one
    final BillingCardCipher cipher =
        new BillingCardCipher(new EncryptionService("TdbPDL8k3c7zPbbyWnh/jdjyaBaT8kWNMdh2ICsbC04="));
    final UUID tenant = UUID.randomUUID();
    final UUID pm = UUID.randomUUID();

    @Test
    void c1_roundTrip_v2Only_neverPlaintext() {
        String token = cipher.encryptCardToken(tenant, pm, "live", "tok_secret");
        String agreement = cipher.encryptAgreementId(tenant, pm, "live", "agr_secret");
        assertThat(token).startsWith("v2:").doesNotContain("tok_secret");
        assertThat(agreement).startsWith("v2:").doesNotContain("agr_secret");
        assertThat(cipher.decryptCardToken(tenant, pm, "live", token)).isEqualTo("tok_secret");
        assertThat(cipher.decryptAgreementId(tenant, pm, "live", agreement)).isEqualTo("agr_secret");
    }

    @Test
    void c2_aCopiedCiphertextDoesNotOpen_onAnotherTenantRowOrMode() {
        String ct = cipher.encryptCardToken(tenant, pm, "live", "tok_secret");
        assertThatThrownBy(() -> cipher.decryptCardToken(UUID.randomUUID(), pm, "live", ct)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> cipher.decryptCardToken(tenant, UUID.randomUUID(), "live", ct)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> cipher.decryptCardToken(tenant, pm, "test", ct)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void c3_swappingTheTwoCiphertextsWithinOneRow_doesNotDecrypt() {
        String token = cipher.encryptCardToken(tenant, pm, "live", "tok_secret");
        String agreement = cipher.encryptAgreementId(tenant, pm, "live", "agr_secret");
        assertThatThrownBy(() -> cipher.decryptCardToken(tenant, pm, "live", agreement))
            .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> cipher.decryptAgreementId(tenant, pm, "live", token))
            .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void c4_aadCarriesTheFieldLabel_andModeMustBeTestOrLive() {
        assertThat(BillingCardCipher.aad(tenant, pm, "test", BillingCardCipher.Field.CARD_TOKEN))
            .isEqualTo(tenant + "|" + pm + "|test|card_token");
        assertThat(BillingCardCipher.aad(tenant, pm, "live", BillingCardCipher.Field.AGREEMENT_ID))
            .isEqualTo(tenant + "|" + pm + "|live|agreement_id");
        assertThatThrownBy(() -> cipher.encryptCardToken(tenant, pm, "prod", "x")).isInstanceOf(IllegalArgumentException.class);
    }
}
