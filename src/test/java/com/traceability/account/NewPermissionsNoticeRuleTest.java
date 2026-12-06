package com.traceability.account;

import com.traceability.integrations.shopify.ShopifyScopeListsTest;
import com.traceability.integrations.shopify.StoreRepository;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Returns → Shopify R1 (2026-12-06): the owner's "Approve Traced's new Shopify permissions" notice
 * (ConnectionsController.newPermissionsNeeded) shows while the store lacks ANY declared scope — no longer only the S1
 * returns read scopes — still behind shopify.new-scopes-notice, owner of a connected OAuth store only.
 */
class NewPermissionsNoticeRuleTest {

    /** What every OAuth store holds today (traced-26): the S1 scopes, none of R1's writes. */
    static final String LIVE_TRACED_26 =
        "read_customers,read_fulfillments,read_merchant_managed_fulfillment_orders,read_orders,read_products,"
            + "read_returns,write_inventory,write_locations,write_returns,write_shipping";

    static String declared() throws IOException {
        return String.join(",", ShopifyScopeListsTest.ymlScopes());
    }

    static StoreRepository.Store oauth(String scopes) {
        return new StoreRepository.Store(UUID.randomUUID(), "r1.myshopify.com", "connected", "oauth", "completed",
                                         scopes, null);
    }

    @Test
    void p1_storeMissingOnlyTheR1Scopes_seesIt() throws IOException {
        assertThat(ConnectionsController.newPermissionsNeeded(true, "owner", oauth(LIVE_TRACED_26), declared()))
            .isTrue();
        assertThat(ConnectionsController.newPermissionsNeeded(true, "owner",
                oauth(LIVE_TRACED_26 + ",write_orders"), declared()))
            .as("one of the two still missing").isTrue();
    }

    @Test
    void p2_everythingGranted_hidden() throws IOException {
        assertThat(ConnectionsController.newPermissionsNeeded(true, "owner", oauth(declared()), declared())).isFalse();
        // Shopify echoes write_X without read_X: still all granted (write covers read).
        String echoed = LIVE_TRACED_26.replace("read_orders,", "").replace("read_merchant_managed_fulfillment_orders,", "")
            + ",write_orders,write_merchant_managed_fulfillment_orders";
        assertThat(ConnectionsController.newPermissionsNeeded(true, "owner", oauth(echoed), declared()))
            .as("write implies read").isFalse();
    }

    @Test
    void p3_flagOff_hidden() throws IOException {
        assertThat(ConnectionsController.newPermissionsNeeded(false, "owner", oauth(LIVE_TRACED_26), declared()))
            .isFalse();
        assertThat(ConnectionsController.newPermissionsNeeded(false, "owner", oauth(null), declared())).isFalse();
    }

    @Test
    void p4_notOwner_customApp_disconnected_hidden() throws IOException {
        assertThat(ConnectionsController.newPermissionsNeeded(true, "manager", oauth(LIVE_TRACED_26), declared()))
            .isFalse();
        assertThat(ConnectionsController.newPermissionsNeeded(true, "owner",
                new StoreRepository.Store(UUID.randomUUID(), "r1.myshopify.com", "connected", "custom_app_cc",
                                          "completed", LIVE_TRACED_26, null), declared()))
            .as("custom apps set their own scopes").isFalse();
        assertThat(ConnectionsController.newPermissionsNeeded(true, "owner",
                new StoreRepository.Store(UUID.randomUUID(), "r1.myshopify.com", "disconnected", "oauth",
                                          "completed", LIVE_TRACED_26, null), declared()))
            .isFalse();
    }

    @Test
    void p5_noScopesStored_seesIt() throws IOException {
        assertThat(ConnectionsController.newPermissionsNeeded(true, "owner", oauth(null), declared())).isTrue();
    }
}
