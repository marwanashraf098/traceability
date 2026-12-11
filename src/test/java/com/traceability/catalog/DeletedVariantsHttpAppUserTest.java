package com.traceability.catalog;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.TestPostgres;
import com.traceability.identity.JwtService;
import com.traceability.integrations.bosta.BostaV2Client;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyOrderPriceGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.inventory.ExceptionService;
import com.traceability.notifications.EmailGateway;
import com.traceability.tenancy.TenantContext;
import org.jobrunr.scheduling.JobScheduler;
import org.junit.jupiter.api.*;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Deleted Shopify variants, Part B (V293) — the WHOLE app on app_user (RLS on), real HTTP, Shopify mocked. Fixtures are
 * the real shape: a product whose variant was "replaced" in Shopify — same title, new id (Allshades / hs-sparkle).
 *
 *   d1 detection: products/update without D's id + nodes(ids:) null → D marked; with nothing in custody it disappears
 *      from receiving search and /catalog; with pieces in custody it stays with shopifyDeleted: true (catalog, stock,
 *      Lookup); the live twin never carries the key (golden shape)
 *   d2 a variant missing from the payload whose node still exists → not marked; a marked node that comes back → cleared
 *   d3 products/delete → every variant of the product checked and marked
 *   d4 409 VARIANT_DELETED_IN_SHOPIFY: receiving line, factory label run; transfer scan-out refused; Lookup of the
 *      piece still works
 *   d5 failed claims on a marked variant → failure_class 'variant_deleted', no retry; only shopify_variant_deleted
 *      raises (no inventory_increment_sync_failed); it clears once the pieces moved
 *   d6 backfill: dry run writes nothing; apply writes only the three columns (no piece, no claim status, no Shopify write)
 *   r1 remap, Rove: options compared only when both have them → applies via POST /variants/{id}/remap
 *   r2 remap, Burgundy: dead receipt claim APPLIED before the deletion → moves, a new +N on the live twin
 *   r3 remap: dead claim applied AFTER the deletion → refused
 *   r4 remap: deletion time unknown (no proof of deletion at all) → refused
 *   r5 a moving piece's failed return +1 (variant_deleted) → superseded; the live variant gets the receipt's +1 only
 *   r6 a moving piece's failed −1 ("product was deleted") → superseded, nothing sent for it
 *   r7 any other failed claim on a moving piece → still refused
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DeletedVariantsHttpAppUserTest {

    static final String OPS = "ops-secret-deleted-variants";
    static final String SCOPES = "read_orders,write_inventory,read_products,write_locations,read_locations";
    static final String DELETED = "Activation at the Traced location failed (adjust not sent): inventoryActivate failed: " +
        "The product couldn't be stocked at Traced Main Warehouse because the product was deleted.";

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            TestPostgres.newContainer()
                    .withDatabaseName("traceability_test")
                    .withUsername("postgres")
                    .withPassword("postgres");

    static {
        POSTGRES.start();
        try (var c = java.sql.DriverManager.getConnection(POSTGRES.getJdbcUrl(), "postgres", "postgres");
             var st = c.createStatement()) {
            st.execute("CREATE ROLE app_user LOGIN PASSWORD 'testpw'");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url",      POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", () -> "app_user");
        r.add("spring.datasource.password", () -> "testpw");
        r.add("spring.flyway.url",          POSTGRES::getJdbcUrl);
        r.add("spring.flyway.user",         POSTGRES::getUsername);
        r.add("spring.flyway.password",     POSTGRES::getPassword);
        r.add("analytics.settlement.refresh-enabled", () -> "false");
        r.add("traced.shopify-returns.backfill.enabled", () -> "false");
        r.add("shopify.webhook-topics-backfill.enabled", () -> "false");
        r.add("traced.catalog-backfill.enabled", () -> "false");
        r.add("traced.ops-secret", () -> OPS);
    }

    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate appJdbc;
    @Autowired VariantDeletion deletion;
    @Autowired ExceptionService exceptions;
    @Autowired JwtService jwt;
    @MockBean ShopifyGateway shopifyGateway;
    @MockBean ShopifyTokenProvider tokenProvider;
    @MockBean ShopifyOrderPriceGateway prices;
    @MockBean JobScheduler jobScheduler;
    @MockBean BostaV2Client bostaV2;
    @MockBean EmailGateway email;

    final ObjectMapper mapper = new ObjectMapper();
    final AtomicInteger seq = new AtomicInteger();
    JdbcTemplate owner;

    record T(UUID tenant, UUID store, String shop, UUID main, String traced, UUID user, String token, UUID product,
             String productGid, UUID dead, String deadGid, String deadItem, UUID live, String liveGid, String liveItem) {}

    @BeforeAll
    void ownerJdbc() {
        owner = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres"));
    }

    @BeforeEach
    void stubs() {
        Mockito.reset(shopifyGateway, tokenProvider);
        when(tokenProvider.getValidToken(any())).thenReturn("tok");
    }

    @AfterEach
    void clear() { TenantContext.clear(); }

    @Test
    void d0_theAppRunsAsAppUser() {
        assertThat(appJdbc.queryForObject("SELECT current_user", String.class)).isEqualTo("app_user");
    }

    // ── d1 ────────────────────────────────────────────────────────────────────────

    @Test
    void d1_replacedVariant_markedAfterNodesRead_hiddenWithoutCustody_badgedWithCustody() throws Exception {
        T t = tenant("d1", "{\"option1\":\"XL\"}", "{\"option1\":\"XL\"}");
        nodesMissing(t, t.deadGid());

        // products/update names only the new id: D is a candidate, the nodes read confirms it.
        List<UUID> cands = deletion.webhookCandidates(t.tenant(), t.store(), t.productGid(), List.of(t.liveGid()));
        assertThat(cands).containsExactly(t.dead());
        VariantDeletion.Outcome out = deletion.check(t.tenant(), t.store(), cands, VariantDeletion.Source.WEBHOOK, true);
        assertThat(out.marked()).containsExactly(t.dead());
        assertThat(owner.queryForMap("SELECT shopify_deleted_source, shopify_deleted_at IS NOT NULL AS d FROM variants WHERE id = ?", t.dead()))
            .containsEntry("shopify_deleted_source", "webhook").containsEntry("d", true);

        // No piece in custody: gone from every picker.
        assertThat(ids(get(t, "/api/v1/receiving/variants/search?q=Jacket"))).containsExactly(t.live().toString());
        assertThat(catalogVariantIds(get(t, "/api/v1/catalog"))).containsExactly(t.live().toString());
        assertThat(get(t, "/api/v1/catalog").toString()).doesNotContain("shopifyDeleted");

        // With a piece in custody: still listed, with the key (and the live twin without it).
        UUID receipt = receipt(t);
        String piece = piece(t, receipt, "available");
        JsonNode cat = get(t, "/api/v1/catalog");
        assertThat(catalogVariantIds(cat)).containsExactlyInAnyOrder(t.live().toString(), t.dead().toString());
        for (JsonNode v : cat.get("products").get(0).get("variants")) {
            if (v.get("id").asText().equals(t.dead().toString())) assertThat(v.get("shopifyDeleted").asBoolean()).isTrue();
            else assertThat(v.has("shopifyDeleted")).as("key absent unless set").isFalse();
        }
        JsonNode stock = get(t, "/api/v1/inventory/stock");
        int flagged = 0;
        for (JsonNode v : stock.get("items").get(0).get("variants")) if (v.has("shopifyDeleted")) flagged++;
        assertThat(flagged).isEqualTo(1);
        // The shared variant search (receiving + stock-take scope) lists it again — its pieces can be counted; receiving
        // onto it is refused by the 409 (d4).
        assertThat(ids(get(t, "/api/v1/receiving/variants/search?q=Jacket")))
            .containsExactlyInAnyOrder(t.live().toString(), t.dead().toString());
        // Lookup by the piece's barcode still works and names it.
        JsonNode look = get(t, "/api/v1/lookup?q=" + piece);
        assertThat(look.get("variant").get("shopifyDeleted").asBoolean()).isTrue();
        verify(shopifyGateway, times(1)).missingVariantNodes(eq(t.shop()), eq("tok"), eq(List.of(t.deadGid())));
    }

    // ── d2 ────────────────────────────────────────────────────────────────────────

    @Test
    void d2_missingFromPayloadButNodeExists_notMarked_returningNodeClearsMark() {
        T t = tenant("d2", "{\"option1\":\"XL\"}", "{\"option1\":\"XL\"}");
        nodesMissing(t);   // Shopify still has it (a payload that left it out is not proof)
        List<UUID> cands = deletion.webhookCandidates(t.tenant(), t.store(), t.productGid(), List.of(t.liveGid()));
        VariantDeletion.Outcome out = deletion.check(t.tenant(), t.store(), cands, VariantDeletion.Source.WEBHOOK, true);
        assertThat(out.marked()).isEmpty();
        assertThat(owner.queryForObject("SELECT shopify_deleted_at FROM variants WHERE id = ?", Object.class, t.dead())).isNull();

        // Marked earlier; the payload names it again and the node is there → cleared.
        owner.update("UPDATE variants SET shopify_deleted_at = now(), shopify_deleted_source = 'push_error' WHERE id = ?", t.dead());
        cands = deletion.webhookCandidates(t.tenant(), t.store(), t.productGid(), List.of(t.liveGid(), t.deadGid()));
        assertThat(cands).containsExactly(t.dead());
        out = deletion.check(t.tenant(), t.store(), cands, VariantDeletion.Source.WEBHOOK, true);
        assertThat(out.cleared()).containsExactly(t.dead());
        assertThat(owner.queryForMap("SELECT shopify_deleted_at, shopify_deleted_source FROM variants WHERE id = ?", t.dead()))
            .containsEntry("shopify_deleted_at", null).containsEntry("shopify_deleted_source", null);
    }

    // ── d3 ────────────────────────────────────────────────────────────────────────

    @Test
    void d3_productDelete_marksEveryVariant() {
        T t = tenant("d3", "{\"option1\":\"XL\"}", "{\"option1\":\"XL\"}");
        nodesMissing(t, t.deadGid(), t.liveGid());
        List<UUID> cands = deletion.productCandidates(t.tenant(), t.store(), t.productGid());
        assertThat(cands).containsExactlyInAnyOrder(t.dead(), t.live());
        VariantDeletion.Outcome out = deletion.check(t.tenant(), t.store(), cands, VariantDeletion.Source.PRODUCTS_DELETE, true);
        assertThat(out.marked()).containsExactlyInAnyOrder(t.dead(), t.live());
        assertThat(owner.queryForList("SELECT DISTINCT shopify_deleted_source FROM variants WHERE product_id = ?", String.class, t.product()))
            .containsExactly("products_delete");
    }

    // ── d4 ────────────────────────────────────────────────────────────────────────

    @Test
    void d4_blocks409_receivingLabelsTransfers_scanningStillWorks() throws Exception {
        T t = tenant("d4", "{\"option1\":\"XL\"}", "{\"option1\":\"XL\"}");
        mark(t.dead());
        String piece = piece(t, receipt(t), "available");

        // Receiving: a line onto D.
        JsonNode session = post(t, "/api/v1/receiving/sessions", "{\"locationId\":\"" + t.main() + "\"}", 200, 201);
        String sid = session.has("id") ? session.get("id").asText() : session.get("sessionId").asText();
        JsonNode r = post(t, "/api/v1/receiving/sessions/" + sid + "/lines",
            "{\"variantId\":\"" + t.dead() + "\",\"quantity\":2}", 409);
        assertThat(r.get("code").asText()).isEqualTo(VariantDeletion.BLOCKED_CODE);
        assertThat(r.get("message_ar").asText()).isEqualTo(VariantDeletion.BLOCKED_AR);
        // The live twin is fine.
        post(t, "/api/v1/receiving/sessions/" + sid + "/lines", "{\"variantId\":\"" + t.live() + "\",\"quantity\":2}", 200, 201);

        // Factory labels.
        owner.update("UPDATE tenants SET flexible_labeling_enabled = true WHERE id = ?", t.tenant());
        r = post(t, "/api/v1/label-runs", "{\"factoryName\":\"F\",\"lines\":[{\"variantId\":\"" + t.dead() + "\",\"expectedQty\":3}]}", 409);
        assertThat(r.get("code").asText()).isEqualTo(VariantDeletion.BLOCKED_CODE);

        // Transfer scan-out: refused with the code.
        UUID showroom = UUID.randomUUID(), transfer = UUID.randomUUID();
        owner.update("INSERT INTO locations (id, tenant_id, name, type) VALUES (?, ?, 'Showroom', 'warehouse')", showroom, t.tenant());
        owner.update("INSERT INTO transfers (id, tenant_id, transfer_type, transfer_mode, shopify_sync_mode, destination_location_id, " +
            "status, created_by) VALUES (?, ?, 'showroom', 'round_trip', 'remove', ?, 'preparing', ?)", transfer, t.tenant(), showroom, t.user());
        r = post(t, "/api/v1/transfers/" + transfer + "/scan-out", "{\"barcode\":\"" + piece + "\"}", 200);
        assertThat(r.get("success").asBoolean()).isFalse();
        assertThat(r.get("code").asText()).isEqualTo(VariantDeletion.BLOCKED_CODE);
        assertThat(owner.queryForObject("SELECT status::text FROM pieces WHERE id = ?", String.class, piece)).isEqualTo("available");

        // Scanning the existing piece in Lookup keeps working.
        assertThat(get(t, "/api/v1/lookup?q=" + piece).get("id").asText()).isEqualTo(piece);
    }

    // ── d5 ────────────────────────────────────────────────────────────────────────

    @Test
    void d5_failedClaimsOnMarkedVariant_variantDeletedClass_ownAlertOnly() {
        T t = tenant("d5", "{\"option1\":\"XL\"}", "{\"option1\":\"XL\"}");
        UUID receipt = receipt(t);
        piece(t, receipt, "available");
        long claim = deadClaim(t, receipt, "failed", 5, null);
        Set<String> before = alertTypes(t);
        assertThat(before).contains("inventory_increment_sync_failed").doesNotContain("shopify_variant_deleted");

        nodesMissing(t, t.deadGid());
        deletion.check(t.tenant(), t.store(), List.of(t.dead()), VariantDeletion.Source.PUSH_ERROR, true);

        assertThat(owner.queryForMap("SELECT failure_class, next_attempt_at FROM shopify_inventory_adjustments WHERE id = ?", claim))
            .containsEntry("failure_class", "variant_deleted").containsEntry("next_attempt_at", null);
        Set<String> after = alertTypes(t);
        assertThat(after).contains("shopify_variant_deleted").doesNotContain("inventory_increment_sync_failed");
        Map<String, Object> alert = TenantContext.runAs(t.tenant(), () -> exceptions.detectAllOpen()).stream()
            .filter(e -> "shopify_variant_deleted".equals(e.get("type"))).findFirst().orElseThrow();
        assertThat(alert.get("severity")).isEqualTo("MEDIUM");
        assertThat(alert.get("subject_key")).isEqualTo("shopify_variant_deleted:" + t.dead());

        // The pieces leave the variant (here: sold) → the alert clears.
        owner.update("UPDATE pieces SET status = 'sold' WHERE variant_id = ?", t.dead());
        assertThat(alertTypes(t)).doesNotContain("shopify_variant_deleted");
    }

    // ── d6 ────────────────────────────────────────────────────────────────────────

    @Test
    void d6_backfill_dryRunWritesNothing_applyWritesOnlyTheColumns() throws Exception {
        T t = tenant("d6", "{\"option1\":\"XL\"}", "{\"option1\":\"XL\"}");
        UUID receipt = receipt(t);
        String piece = piece(t, receipt, "available");
        long claim = deadClaim(t, receipt, "failed", 5, null);
        nodesMissing(t, t.deadGid());

        JsonNode dry = ops("{\"tenantId\":\"" + t.tenant() + "\",\"apply\":false}");
        assertThat(dry.get("mode").asText()).isEqualTo("dry_run");
        JsonNode store = dry.get("tenants").get(0).get("stores").get(0);
        assertThat(store.get("marked").get(0).get("variantId").asText()).isEqualTo(t.dead().toString());
        assertThat(store.get("marked").get(0).get("piecesInCustody").asInt()).isEqualTo(1);
        assertThat(owner.queryForObject("SELECT shopify_deleted_at FROM variants WHERE id = ?", Object.class, t.dead())).isNull();
        assertThat(owner.queryForObject("SELECT failure_class FROM shopify_inventory_adjustments WHERE id = ?", String.class, claim))
            .isEqualTo("never_sent");

        ops("{\"tenantId\":\"" + t.tenant() + "\",\"apply\":true}");
        assertThat(owner.queryForObject("SELECT shopify_deleted_source FROM variants WHERE id = ?", String.class, t.dead()))
            .isEqualTo("backfill");
        assertThat(owner.queryForObject("SELECT shopify_deleted_at FROM variants WHERE id = ?", Object.class, t.live())).isNull();
        assertThat(owner.queryForMap("SELECT status::text AS s, variant_id FROM pieces WHERE id = ?", piece))
            .containsEntry("s", "available").containsEntry("variant_id", t.dead());
        assertThat(owner.queryForObject("SELECT status FROM shopify_inventory_adjustments WHERE id = ?", String.class, claim))
            .isEqualTo("failed");
        verify(shopifyGateway, never()).adjustInventoryQuantities(any(), any(), any(), any(), anyInt(), any(), any());
        verify(shopifyGateway, never()).activateInventoryItem(any(), any(), any(), any(), any());
    }

    // ── r1–r4 remap rules ─────────────────────────────────────────────────────────

    @Test
    void r1_rove_optionsComparedOnlyWhenBothSet_appliesInApp() throws Exception {
        // D: a REST raw (option1 filled); L: a GraphQL raw (no option keys → option1..3 NULL).
        T t = tenant("r1", "{\"id\":1,\"option1\":\"dark brown\"}", "{\"gid\":\"x\",\"sku\":\"s\",\"title\":\"Dark Brown\"}");
        UUID receipt = receipt(t);
        for (int i = 0; i < 3; i++) piece(t, receipt, "available");
        deadClaim(t, receipt, "failed", 5, null);
        twinAtMain(t, 0);

        JsonNode cands = get(t, "/api/v1/variants/" + t.dead() + "/remap-candidates");
        assertThat(cands.get("candidates").get(0).get("status").asText()).as(cands.toString()).isEqualTo("would_apply");

        JsonNode p = post(t, "/api/v1/variants/" + t.dead() + "/remap", "{\"toVariantId\":\"" + t.live() + "\"}", 200);
        assertThat(p.get("status").asText()).isEqualTo("applied");
        assertThat(count("SELECT count(*) FROM pieces WHERE variant_id = ? AND status = 'available'", t.live())).isEqualTo(3);
        verify(shopifyGateway, times(1)).adjustInventoryQuantities(eq(t.shop()), eq("tok"), eq(t.liveItem()), eq(t.traced()),
            eq(3), anyString(), anyString());
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'variant_remap' AND actor_user_id = ?",
            t.tenant(), t.user())).isEqualTo(1);
    }

    @Test
    void r2_burgundy_deadClaimAppliedBeforeDeletion_movesWithNewPlusN() throws Exception {
        T t = tenant("r2", "{\"option1\":\"XL\"}", "{\"option1\":\"XL\"}");
        UUID receipt = receipt(t);
        piece(t, receipt, "available");
        long dead = deadClaim(t, receipt, "applied", 1, "now() - interval '5 days'");
        owner.update("UPDATE variants SET shopify_deleted_at = now() - interval '2 days', shopify_deleted_source = 'backfill' WHERE id = ?", t.dead());
        twinAtMain(t, 0);

        JsonNode p = post(t, "/api/v1/variants/" + t.dead() + "/remap", "{\"toVariantId\":\"" + t.live() + "\"}", 200);
        assertThat(p.get("status").asText()).as(p.toString()).isEqualTo("applied");
        // The applied dead claim stays as history; a new claim on (receipt, L, Main) applied, +1 sent once.
        assertThat(owner.queryForObject("SELECT status FROM shopify_inventory_adjustments WHERE id = ?", String.class, dead))
            .isEqualTo("applied");
        assertThat(owner.queryForMap("SELECT status, delta, trigger_id FROM shopify_inventory_adjustments WHERE variant_id = ?", t.live()))
            .containsEntry("status", "applied").containsEntry("delta", 1).containsEntry("trigger_id", receipt.toString());
        verify(shopifyGateway, times(1)).adjustInventoryQuantities(eq(t.shop()), eq("tok"), eq(t.liveItem()), eq(t.traced()),
            eq(1), anyString(), anyString());
    }

    @Test
    void r3_deadClaimAppliedAfterDeletion_refused() throws Exception {
        T t = tenant("r3", "{\"option1\":\"XL\"}", "{\"option1\":\"XL\"}");
        UUID receipt = receipt(t);
        piece(t, receipt, "available");
        deadClaim(t, receipt, "applied", 1, "now() - interval '1 day'");
        owner.update("UPDATE variants SET shopify_deleted_at = now() - interval '2 days', shopify_deleted_source = 'backfill' WHERE id = ?", t.dead());
        twinAtMain(t, 0);

        JsonNode c = get(t, "/api/v1/variants/" + t.dead() + "/remap-candidates").get("candidates").get(0);
        assertThat(c.get("status").asText()).isEqualTo("refused");
        assertThat(c.get("reason").asText()).isEqualTo("receipt_" + receipt + "_applied_after_deletion");
        post(t, "/api/v1/variants/" + t.dead() + "/remap", "{\"toVariantId\":\"" + t.live() + "\"}", 409);
        assertThat(count("SELECT count(*) FROM pieces WHERE variant_id = ?", t.live())).isZero();
        verify(shopifyGateway, never()).adjustInventoryQuantities(any(), any(), any(), any(), anyInt(), any(), any());
    }

    @Test
    void r4_deletionTimeUnknown_refused() throws Exception {
        // An applied dead claim and no proof of the deletion at all (no mark, no "was deleted" refusal) — never guessed.
        T t = tenant("r4", "{\"option1\":\"XL\"}", "{\"option1\":\"XL\"}");
        UUID receipt = receipt(t);
        piece(t, receipt, "available");
        deadClaim(t, receipt, "applied", 1, "now() - interval '5 days'");
        twinAtMain(t, 0);

        JsonNode res = opsRemap(t);
        assertThat(res.get("pairs").get(0).get("status").asText()).isEqualTo("refused");
        assertThat(res.get("pairs").get(0).get("reason").asText()).isEqualTo("dead_not_proven_deleted");
        verify(shopifyGateway, never()).adjustInventoryQuantities(any(), any(), any(), any(), anyInt(), any(), any());
    }

    // ── r5–r7 a moving piece's own failed claim (approved 2026-12-11: supersede only) ─────────────────────────

    @Test
    void r5_failedReturnPlusOne_variantDeleted_supersededAndCountedOnceOnLive() throws Exception {
        T t = tenant("r5", "{\"option1\":\"XL\"}", "{\"option1\":\"XL\"}");
        UUID receipt = receipt(t);
        String piece = piece(t, receipt, "available");
        deadClaim(t, receipt, "failed", 5, null);
        long ret = pieceClaim(t, "return_inspection", piece + ":" + UUID.randomUUID(), 1, "variant_deleted", "inventoryAdjust failed");
        twinAtMain(t, 0);

        JsonNode p = post(t, "/api/v1/variants/" + t.dead() + "/remap", "{\"toVariantId\":\"" + t.live() + "\"}", 200);
        assertThat(p.get("status").asText()).as(p.toString()).isEqualTo("applied");
        assertThat(owner.queryForObject("SELECT status FROM shopify_inventory_adjustments WHERE id = ?", String.class, ret))
            .isEqualTo("superseded_by_repair");
        // The live variant gets exactly the receipt's +1 for the piece — the return +1 is never re-sent on top.
        assertThat(count("SELECT count(*) FROM shopify_inventory_adjustments WHERE variant_id = ?", t.live())).isEqualTo(1);
        verify(shopifyGateway, times(1)).adjustInventoryQuantities(any(), any(), any(), any(), anyInt(), any(), any());
        verify(shopifyGateway, times(1)).adjustInventoryQuantities(eq(t.shop()), eq("tok"), eq(t.liveItem()), eq(t.traced()),
            eq(1), anyString(), anyString());
    }

    @Test
    void r6_failedMinusOne_productWasDeleted_supersededNothingSent() throws Exception {
        T t = tenant("r6", "{\"option1\":\"XL\"}", "{\"option1\":\"XL\"}");
        UUID receipt = receipt(t);
        String piece = piece(t, receipt, "available");
        deadClaim(t, receipt, "failed", 5, null);
        long hold = pieceClaim(t, "hold_enter", piece + ":" + UUID.randomUUID(), -1, "rejected", DELETED);
        twinAtMain(t, 0);

        JsonNode p = post(t, "/api/v1/variants/" + t.dead() + "/remap", "{\"toVariantId\":\"" + t.live() + "\"}", 200);
        assertThat(p.get("status").asText()).as(p.toString()).isEqualTo("applied");
        assertThat(owner.queryForObject("SELECT status FROM shopify_inventory_adjustments WHERE id = ?", String.class, hold))
            .isEqualTo("superseded_by_repair");
        verify(shopifyGateway, never()).pushHoldEnter(any(), any(), any(), any(), anyInt(), any(), any());
        verify(shopifyGateway, times(1)).adjustInventoryQuantities(any(), any(), any(), any(), anyInt(), any(), any());
    }

    @Test
    void r7_unrelatedFailedClaimOnMovingPiece_stillRefused() throws Exception {
        T t = tenant("r7", "{\"option1\":\"XL\"}", "{\"option1\":\"XL\"}");
        UUID receipt = receipt(t);
        String piece = piece(t, receipt, "available");
        deadClaim(t, receipt, "failed", 5, null);
        long other = pieceClaim(t, "return_inspection", piece + ":" + UUID.randomUUID(), 1, "rejected", "THROTTLED");
        twinAtMain(t, 0);

        JsonNode c = get(t, "/api/v1/variants/" + t.dead() + "/remap-candidates").get("candidates").get(0);
        assertThat(c.get("reason").asText()).isEqualTo("piece_shopify_claim_open");
        post(t, "/api/v1/variants/" + t.dead() + "/remap", "{\"toVariantId\":\"" + t.live() + "\"}", 409);
        assertThat(owner.queryForObject("SELECT status FROM shopify_inventory_adjustments WHERE id = ?", String.class, other))
            .isEqualTo("failed");
        assertThat(count("SELECT count(*) FROM pieces WHERE variant_id = ?", t.live())).isZero();
        verify(shopifyGateway, never()).adjustInventoryQuantities(any(), any(), any(), any(), anyInt(), any(), any());
    }

    // ── helpers ───────────────────────────────────────────────────────────────────

    private void nodesMissing(T t, String... gids) {
        when(shopifyGateway.missingVariantNodes(eq(t.shop()), any(), anyList())).thenReturn(new HashSet<>(List.of(gids)));
    }

    private void mark(UUID variant) {
        owner.update("UPDATE variants SET shopify_deleted_at = now(), shopify_deleted_source = 'webhook' WHERE id = ?", variant);
    }

    private void twinAtMain(T t, int onHand) {
        when(shopifyGateway.fetchMainLevels(eq(t.shop()), any(), eq(t.traced()), eq(List.of(t.liveItem()))))
            .thenReturn(List.of(new ShopifyGateway.MainLevel(t.liveItem(), true, onHand, onHand, 0, 0)));
    }

    private Set<String> alertTypes(T t) {
        Set<String> out = new TreeSet<>();
        for (Map<String, Object> e : TenantContext.runAs(t.tenant(), () -> exceptions.detectAllOpen())) {
            out.add(String.valueOf(e.get("type")));
        }
        return out;
    }

    private JsonNode get(T t, String path) throws Exception {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(t.token());
        ResponseEntity<String> r = rest.exchange(path, HttpMethod.GET, new HttpEntity<>(h), String.class);
        assertThat(r.getStatusCode().value()).as(path + " " + r.getBody()).isEqualTo(200);
        return mapper.readTree(r.getBody());
    }

    private JsonNode post(T t, String path, String body, int... ok) throws Exception {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(t.token());
        h.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> r = rest.exchange(path, HttpMethod.POST, new HttpEntity<>(body, h), String.class);
        int s = r.getStatusCode().value();
        assertThat(Arrays.stream(ok).anyMatch(x -> x == s)).as(path + " → " + s + " " + r.getBody()).isTrue();
        return r.getBody() == null ? mapper.createObjectNode() : mapper.readTree(r.getBody());
    }

    private JsonNode ops(String body) throws Exception {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set("X-Ops-Secret", OPS);
        ResponseEntity<String> r = rest.exchange("/api/v1/ops/variant-deletion/backfill", HttpMethod.POST,
            new HttpEntity<>(body, h), String.class);
        assertThat(r.getStatusCode().value()).as(r.getBody()).isEqualTo(200);
        return mapper.readTree(r.getBody());
    }

    private JsonNode opsRemap(T t) throws Exception {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set("X-Ops-Secret", OPS);
        String body = "{\"tenantId\":\"" + t.tenant() + "\",\"apply\":true,\"pairs\":[{\"deadVariantId\":\"" + t.dead() +
            "\",\"liveVariantId\":\"" + t.live() + "\"}]}";
        ResponseEntity<String> r = rest.exchange("/api/v1/ops/variant-remap", HttpMethod.POST, new HttpEntity<>(body, h), String.class);
        assertThat(r.getStatusCode().value()).as(r.getBody()).isEqualTo(200);
        return mapper.readTree(r.getBody());
    }

    private static List<String> ids(JsonNode arr) {
        List<String> out = new ArrayList<>();
        arr.forEach(n -> out.add(n.get("id").asText()));
        return out;
    }

    private static List<String> catalogVariantIds(JsonNode cat) {
        List<String> out = new ArrayList<>();
        cat.get("products").forEach(p -> p.get("variants").forEach(v -> out.add(v.get("id").asText())));
        return out;
    }

    private int count(String sql, Object... args) {
        Integer n = owner.queryForObject(sql, Integer.class, args);
        return n == null ? 0 : n;
    }

    private T tenant(String name, String deadRaw, String liveRaw) {
        UUID tenant = UUID.randomUUID(), store = UUID.randomUUID(), main = UUID.randomUUID(), user = UUID.randomUUID();
        UUID product = UUID.randomUUID(), dead = UUID.randomUUID(), live = UUID.randomUUID();
        String shop = name + "-" + tenant.toString().substring(0, 6) + ".myshopify.com";
        String traced = "gid://shopify/Location/9227" + (1000 + seq.incrementAndGet());
        String productGid = "gid://shopify/Product/7" + seq.incrementAndGet();
        String deadGid = "gid://shopify/ProductVariant/1" + seq.incrementAndGet();
        String liveGid = "gid://shopify/ProductVariant/2" + seq.incrementAndGet();
        String deadItem = "gid://shopify/InventoryItem/dead-" + dead.toString().substring(0, 6);
        String liveItem = "gid://shopify/InventoryItem/live-" + live.toString().substring(0, 6);
        owner.update("INSERT INTO tenants (id, name) VALUES (?, ?)", tenant, "Tenant " + name);
        owner.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role) VALUES (?, ?, 'Owner', ?, 'h', 'owner')",
            user, tenant, name + "-" + tenant.toString().substring(0, 6) + "@test.local");
        owner.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status, import_status, access_token_scopes, last_sync_at) " +
            "VALUES (?, ?, 'shopify', ?, 'connected', 'completed', ?, now())", store, tenant, shop, SCOPES);
        owner.update("INSERT INTO locations (id, tenant_id, name, type, is_default, is_fulfillment, shopify_location_id, shopify_sync_status) " +
            "VALUES (?, ?, 'Main Warehouse', 'warehouse', true, true, ?, 'linked')", main, tenant, traced);
        owner.update("INSERT INTO products (id, tenant_id, store_id, external_id, title, status) VALUES (?, ?, ?, ?, 'Jacket', 'active')",
            product, tenant, store, productGid);
        // Same title, a new Shopify id: the "replaced" variant.
        owner.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku, raw, shopify_inventory_item_id) " +
            "VALUES (?, ?, ?, ?, 'Dark Brown', ?, ?::jsonb, ?)", dead, tenant, product, deadGid, "SKU-" + name, deadRaw, deadItem);
        owner.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku, raw, shopify_inventory_item_id) " +
            "VALUES (?, ?, ?, ?, 'Dark Brown', ?, ?::jsonb, ?)", live, tenant, product, liveGid, "SKU-" + name, liveRaw, liveItem);
        String token = jwt.issueAccessToken(user, tenant, "owner");
        return new T(tenant, store, shop, main, traced, user, token, product, productGid, dead, deadGid, deadItem, live, liveGid, liveItem);
    }

    private UUID receipt(T t) {
        UUID receipt = UUID.randomUUID();
        owner.update("INSERT INTO receipts (id, tenant_id, received_by, location_id) VALUES (?, ?, ?, ?)",
            receipt, t.tenant(), t.user(), t.main());
        return receipt;
    }

    /** The dead variant's receiving claim for {@code receipt}: failed ("…the product was deleted", never_sent, {@code n}
     *  attempts, delta 1) or applied ({@code n} = delta). */
    private long deadClaim(T t, UUID receipt, String status, int n, String appliedAt) {
        int delta = n;
        if ("applied".equals(status)) {
            return owner.queryForObject("INSERT INTO shopify_inventory_adjustments (tenant_id, batch_id, variant_id, location_id, " +
                "delta, trigger_type, trigger_id, status, attempt_count, applied_at, created_at) VALUES (?, ?, ?, ?, ?, " +
                "'receiving_session', ?, 'applied', 1, " + appliedAt + ", " + appliedAt + ") RETURNING id",
                Long.class, t.tenant(), UUID.randomUUID(), t.dead(), t.main(), delta, receipt.toString());
        }
        return owner.queryForObject("INSERT INTO shopify_inventory_adjustments (tenant_id, batch_id, variant_id, location_id, " +
            "delta, trigger_type, trigger_id, payload, status, attempt_count, failure_class, error, first_attempt_at, " +
            "last_attempt_at, next_attempt_at, created_at) VALUES (?, ?, ?, ?, ?, 'receiving_session', ?, " +
            "'{\"reason\":\"received\"}'::jsonb, 'failed', ?, 'never_sent', ?, now() - interval '3 days', now() - interval '3 days', " +
            "CASE WHEN ? < 5 THEN now() + interval '1 hour' END, now() - interval '3 days') RETURNING id",
            Long.class, t.tenant(), UUID.randomUUID(), t.dead(), t.main(), 1, receipt.toString(), delta, DELETED, delta);
    }

    /** A moving piece's own failed claim on the DEAD variant at Main (trigger_id = piece:…). */
    private long pieceClaim(T t, String triggerType, String triggerId, int delta, String failureClass, String error) {
        return owner.queryForObject("INSERT INTO shopify_inventory_adjustments (tenant_id, batch_id, variant_id, location_id, " +
            "delta, trigger_type, trigger_id, status, attempt_count, failure_class, error, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, " +
            "'failed', 1, ?, ?, now() - interval '1 day') RETURNING id",
            Long.class, t.tenant(), UUID.randomUUID(), t.dead(), t.main(), delta, triggerType, triggerId, failureClass, error);
    }

    private String piece(T t, UUID receipt, String status) {
        int k = seq.incrementAndGet();
        String id = "01DV" + UUID.randomUUID().toString().replace("-", "").substring(0, 22).toUpperCase();
        owner.update("INSERT INTO pieces (id, tenant_id, variant_id, status, barcode, short_code, current_location_id, receipt_id) " +
            "VALUES (?, ?, ?, ?::piece_status, ?, ?, ?, ?)",
            id, t.tenant(), t.dead(), status, "PS-" + id, String.format("D%07d", k), t.main(), receipt);
        return id;
    }
}
