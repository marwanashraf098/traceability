package com.traceability.billing.kashier;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Kashier S3 — the merchantOrderId format: round trip, shape, and that anything else parses to empty. */
class MerchantOrderIdsTest {

    @Test
    void m1_roundTrip_shape_lengthAndAlphabet() {
        for (int i = 0; i < 500; i++) {
            UUID t = UUID.randomUUID();
            UUID a = UUID.randomUUID();
            String ref = MerchantOrderIds.generate(t, a);
            assertThat(ref).hasSize(57).startsWith("trc-").matches("trc-[a-z2-7]{26}-[a-z2-7]{26}");
            assertThat(MerchantOrderIds.parse(ref)).contains(new MerchantOrderIds.Ref(t, a));
        }
        UUID zero = new UUID(0, 0);
        UUID ones = new UUID(-1L, -1L);
        assertThat(MerchantOrderIds.parse(MerchantOrderIds.generate(zero, ones)))
            .contains(new MerchantOrderIds.Ref(zero, ones));
    }

    @Test
    void m2_anythingElse_isEmpty() {
        String ok = MerchantOrderIds.generate(UUID.randomUUID(), UUID.randomUUID());
        assertThat(MerchantOrderIds.parse(null)).isEmpty();
        assertThat(MerchantOrderIds.parse("")).isEmpty();
        assertThat(MerchantOrderIds.parse("spike-e3-contauth-1")).isEmpty();
        assertThat(MerchantOrderIds.parse(ok.toUpperCase())).isEmpty();
        assertThat(MerchantOrderIds.parse(ok.substring(0, 56))).isEmpty();
        assertThat(MerchantOrderIds.parse(ok + "a")).isEmpty();
        assertThat(MerchantOrderIds.parse(" " + ok)).isEmpty();
        assertThat(MerchantOrderIds.parse("trx-" + ok.substring(4))).isEmpty();
        // the 2 pad bits of each part's last character must be zero: 'b' (00001) there is a non-canonical spelling
        assertThat(MerchantOrderIds.parse(ok.substring(0, 29) + "b" + ok.substring(30))).isEmpty();
        assertThat(MerchantOrderIds.parse(ok.substring(0, 56) + "b")).isEmpty();
    }

    @Test
    void m3_nullIds_refused() {
        assertThatThrownBy(() -> MerchantOrderIds.generate(null, UUID.randomUUID()))
            .isInstanceOf(IllegalArgumentException.class);
    }
}
