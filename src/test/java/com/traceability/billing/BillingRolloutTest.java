package com.traceability.billing;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BillingRolloutTest {

    static final UUID A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    static final UUID B = UUID.fromString("22222222-2222-2222-2222-222222222222");

    @Test
    void b1_defaultOff_forEveryone() {
        BillingRollout r = new BillingRollout(false, "");
        assertThat(r.on(A)).isFalse();
        assertThat(r.on(null)).isFalse();
        assertThat(r.anyOn()).isFalse();
    }

    @Test
    void b2_listedTenantsOnly() {
        BillingRollout r = new BillingRollout(false, " " + A + " ,, ");
        assertThat(r.on(A)).isTrue();
        assertThat(r.on(B)).isFalse();
        assertThat(r.on(null)).isFalse();
        assertThat(r.anyOn()).isTrue();
    }

    @Test
    void b3_globalFlag_everyTenant() {
        BillingRollout r = new BillingRollout(true, "");
        assertThat(r.on(A)).isTrue();
        assertThat(r.on(B)).isTrue();
    }

    @Test
    void b4_anEntryThatIsntATenantId_stopsStartup_withoutEchoingIt() {
        assertThatThrownBy(() -> new BillingRollout(false, A + ",not-a-tenant"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("TRACED_BILLING_TENANTS")
            .hasMessageNotContaining("not-a-tenant");
        assertThatThrownBy(() -> new BillingRollout(false, "1-1-1-1-1"))
            .isInstanceOf(IllegalStateException.class);
    }
}
