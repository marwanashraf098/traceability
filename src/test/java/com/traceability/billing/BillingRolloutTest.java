package com.traceability.billing;

import com.traceability.demo.DemoSeeder;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The list / flag logic. The demo / review / simulated exclusions against a real DB: BillingSchemaTest.b*. */
class BillingRolloutTest {

    static final UUID A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    static final UUID B = UUID.fromString("22222222-2222-2222-2222-222222222222");

    static BillingRollout rollout(boolean everyone, String list) {
        return new BillingRollout(everyone, list, id -> true);
    }

    @Test
    void b1_defaultOff_forEveryone() {
        BillingRollout r = rollout(false, "");
        assertThat(r.on(A)).isFalse();
        assertThat(r.on(null)).isFalse();
    }

    @Test
    void b2_listedTenantsOnly() {
        BillingRollout r = rollout(false, " " + A + " ,, ");
        assertThat(r.on(A)).isTrue();
        assertThat(r.on(B)).isFalse();
        assertThat(r.on(null)).isFalse();
    }

    @Test
    void b3_globalFlag_everyTenant() {
        BillingRollout r = rollout(true, "");
        assertThat(r.on(A)).isTrue();
        assertThat(r.on(B)).isTrue();
    }

    @Test
    void b4_anEntryThatIsntATenantId_stopsStartup_withoutEchoingIt() {
        assertThatThrownBy(() -> rollout(false, A + ",not-a-tenant"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("TRACED_BILLING_TENANTS")
            .hasMessageNotContaining("not-a-tenant");
        assertThatThrownBy(() -> rollout(false, "1-1-1-1-1"))
            .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void b5_notARealMerchant_isOff_evenListedOrGlobal() {
        assertThat(new BillingRollout(false, A.toString(), id -> false).on(A)).isFalse();
        assertThat(new BillingRollout(true, "", id -> false).on(A)).isFalse();
    }

    @Test
    void b6_theDemoTenantId_isOff_withoutAsking() {
        UUID demo = DemoSeeder.DEMO_TENANT_ID;
        BillingRollout r = new BillingRollout(true, demo.toString(), id -> { throw new AssertionError("not asked"); });
        assertThat(r.on(demo)).isFalse();
    }
}
