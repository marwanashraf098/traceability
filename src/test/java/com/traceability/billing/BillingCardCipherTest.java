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
        String ct = cipher.encrypt(tenant, pm, "live", "tok_secret");
        assertThat(ct).startsWith("v2:").doesNotContain("tok_secret");
        assertThat(cipher.decrypt(tenant, pm, "live", ct)).isEqualTo("tok_secret");
    }

    @Test
    void c2_aCopiedCiphertextDoesNotOpen_onAnotherTenantRowOrMode() {
        String ct = cipher.encrypt(tenant, pm, "live", "tok_secret");
        assertThatThrownBy(() -> cipher.decrypt(UUID.randomUUID(), pm, "live", ct)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> cipher.decrypt(tenant, UUID.randomUUID(), "live", ct)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> cipher.decrypt(tenant, pm, "test", ct)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void c3_modeMustBeTestOrLive() {
        assertThatThrownBy(() -> cipher.encrypt(tenant, pm, "prod", "x")).isInstanceOf(IllegalArgumentException.class);
        assertThat(BillingCardCipher.aad(tenant, pm, "test")).isEqualTo(tenant + "|" + pm + "|test");
    }
}
