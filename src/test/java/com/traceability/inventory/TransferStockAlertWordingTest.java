package com.traceability.inventory;

import com.traceability.TestPostgres;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.tenancy.TenantContext;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * C2 (2026-12-10, prod Allshades transfer 7da4263f) — the transfer_stock_not_removed alert never tells a store where Main
 * reconcile WRITES to lower Shopify by hand: reconcile counts the away pieces at Main (their departure never left
 * Shopify), so a hand change would be put back by the next run. Prod config shape: writes for every store except the
 * excluded one.
 *
 *   w1 — write store: "Don't change Shopify by hand", settles on return / contact support (EN + AR), no "Lower them"
 *   w2 — excluded (report-only) store: the old wording, unchanged
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TransferStockAlertWordingTest {

    static final String EXCLUDED_SHOP = "wording-excluded.myshopify.com";

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            TestPostgres.newContainer()
                    .withDatabaseName("traceability_test")
                    .withUsername("postgres")
                    .withPassword("postgres");

    static { POSTGRES.start(); }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url",      POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", POSTGRES::getUsername);
        r.add("spring.datasource.password", POSTGRES::getPassword);
        r.add("spring.flyway.url",          POSTGRES::getJdbcUrl);
        r.add("spring.flyway.user",         POSTGRES::getUsername);
        r.add("spring.flyway.password",     POSTGRES::getPassword);
        r.add("traced.main-reconcile.enabled", () -> "true");
        r.add("traced.main-reconcile.report-only", () -> "false");
        r.add("traced.main-reconcile.write-shops", () -> "all");
        r.add("traced.main-reconcile.write-exclude", () -> EXCLUDED_SHOP);
        r.add("traced.main-reconcile.part1-since", () -> "2026-11-04T00:00:00Z");
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired ExceptionService exceptions;
    @Autowired MainReconcileService reconcile;
    @MockBean ShopifyGateway shopifyGateway;
    @MockBean ShopifyTokenProvider tokenProvider;
    @MockBean JobScheduler jobScheduler;

    @AfterEach
    void clear() { TenantContext.clear(); }

    @Test
    void w1_writeStore_neverAsksForAHandChange() {
        UUID tenant = awayPieceAfterRemap("wording-write.myshopify.com");
        assertThat(reconcile.writesFor(tenant)).isTrue();

        Map<String, Object> a = alert(tenant);
        assertThat(a).isNotNull();
        assertThat(a.get("severity")).isEqualTo("HIGH");
        assertThat((String) a.get("descriptionEn"))
            .startsWith("Transfer to Showroom: Shopify still counts 1 piece(s)")
            .contains("Don't change Shopify by hand")
            .contains("would add them back")
            .contains("settles when the pieces return")
            .contains("contact support")
            .doesNotContain("Lower them in Shopify by hand");
        assertThat((String) a.get("descriptionAr"))
            .contains("لا تعدّل شوبيفاي يدوياً")
            .contains("تواصل مع الدعم")
            .doesNotContain("اخفضها يدوياً");
        assertThat(a.get("suggestedAction")).isEqualTo("settles_on_return");
    }

    @Test
    void w2_reportOnlyStore_keepsTheHandFix() {
        UUID tenant = awayPieceAfterRemap(EXCLUDED_SHOP);
        assertThat(reconcile.writesFor(tenant)).isFalse();

        Map<String, Object> a = alert(tenant);
        assertThat(a).isNotNull();
        assertThat((String) a.get("descriptionEn"))
            .startsWith("Transfer to Showroom: Shopify still counts 1 piece(s)")
            .endsWith("Lower them in Shopify by hand, then resolve.");
        assertThat((String) a.get("descriptionAr")).contains("اخفضها يدوياً");
        assertThat(a.get("suggestedAction")).isEqualTo("verify_shopify_inventory");
    }

    // ── fixtures ────────────────────────────────────────────────────────────────

    /**
     * The prod shape: a pushed send claim that left one piece out (arrival_not_counted), the piece still at the
     * showroom, and its receiving +N at Main applied since (the variant remap's new claim).
     */
    private UUID awayPieceAfterRemap(String shop) {
        UUID tenant = UUID.randomUUID(), store = UUID.randomUUID(), main = UUID.randomUUID(), showroom = UUID.randomUUID();
        UUID user = UUID.randomUUID(), product = UUID.randomUUID(), variant = UUID.randomUUID();
        UUID receipt = UUID.randomUUID(), transfer = UUID.randomUUID();
        String piece = "01WD" + UUID.randomUUID().toString().replace("-", "").substring(0, 22).toUpperCase();
        jdbc.update("INSERT INTO tenants (id, name) VALUES (?, ?)", tenant, "Tenant " + shop);
        jdbc.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role) VALUES (?, ?, 'Owner', ?, 'h', 'owner')",
            user, tenant, tenant + "@test.local");
        jdbc.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status, import_status, last_sync_at) " +
            "VALUES (?, ?, 'shopify', ?, 'connected', 'completed', now())", store, tenant, shop);
        jdbc.update("INSERT INTO locations (id, tenant_id, name, shopify_location_id, shopify_sync_status, is_fulfillment) " +
            "VALUES (?, ?, 'Main Warehouse', ?, 'linked', true)", main, tenant, "gid://shopify/Location/" + shop);
        jdbc.update("INSERT INTO locations (id, tenant_id, name, is_fulfillment) VALUES (?, ?, 'Showroom', false)",
            showroom, tenant);
        jdbc.update("INSERT INTO products (id, tenant_id, store_id, external_id, title, status) VALUES (?, ?, ?, ?, 'P', 'active')",
            product, tenant, store, "gid://shopify/Product/" + shop);
        jdbc.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku) VALUES (?, ?, ?, ?, 'V', ?)",
            variant, tenant, product, "gid://shopify/ProductVariant/" + shop, "SKU-" + shop);
        jdbc.update("INSERT INTO receipts (id, tenant_id, received_by, location_id) VALUES (?, ?, ?, ?)",
            receipt, tenant, user, main);
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, status, barcode, short_code, current_location_id, receipt_id) " +
            "VALUES (?, ?, ?, 'out_on_transfer'::piece_status, ?, 'W0000001', ?, ?)",
            piece, tenant, variant, "PS-" + piece, showroom, receipt);
        jdbc.update("INSERT INTO transfers (id, tenant_id, transfer_type, destination_location_id, status, created_by) " +
            "VALUES (?, ?, 'showroom', ?, 'sent', ?)", transfer, tenant, showroom, user);
        jdbc.update("INSERT INTO transfer_shopify_syncs (tenant_id, transfer_id, location_id, status, payload) " +
            "VALUES (?, ?, ?, 'pushed', ?::jsonb)", tenant, transfer, main,
            "{\"excluded\": [{\"piece_id\": \"" + piece + "\", \"variant_id\": \"" + variant + "\", \"reason\": \"arrival_not_counted\"}]}");
        jdbc.update("INSERT INTO shopify_inventory_adjustments (tenant_id, batch_id, variant_id, location_id, delta, " +
            "trigger_type, trigger_id, payload, status, attempt_count) " +
            "VALUES (?, ?, ?, ?, 1, 'receiving_session', ?, '{}'::jsonb, 'applied', 1)",
            tenant, UUID.randomUUID(), variant, main, receipt.toString());
        return tenant;
    }

    private Map<String, Object> alert(UUID tenant) {
        return TenantContext.runAs(tenant, () -> exceptions.detectAllOpen()).stream()
            .filter(e -> "transfer_stock_not_removed".equals(e.get("type"))).findFirst().orElse(null);
    }
}
