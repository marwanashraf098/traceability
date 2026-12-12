package com.traceability;

import com.traceability.identity.JwtService;
import com.traceability.identity.model.SignupRequest;
import com.traceability.identity.model.TokenResponse;
import com.traceability.integrations.bosta.BostaV2Client;
import com.traceability.integrations.shopify.ShopifyGateway;
import com.traceability.integrations.shopify.ShopifyTokenProvider;
import com.traceability.inventory.UlidGenerator;
import com.traceability.security.EncryptionService;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.*;
import java.util.stream.Collectors;

import static java.util.Map.entry;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * C3c: Coverage enforcement for GET /api/ endpoints.
 *
 * Reflectively discovers every @GetMapping under /api/ via RequestMappingHandlerMapping,
 * then asserts each pattern is either:
 *   (a) COVERED — has a seeded non-empty @Test in this class, or
 *   (b) EXEMPT  — deliberately excluded with a written reason.
 *
 * A new GET endpoint that appears in neither set fails the build until it is
 * consciously placed in one.
 *
 * NOTE: These tests connect as postgres (BYPASSRLS) for simplicity — the same
 * pattern used by other integration test classes.  RLS _correctness_ for the
 * eight fixed endpoints is verified by Day10Test (e/e-pos/e-pos2/e-pos3).
 * This class proves _coverage_ (every endpoint reachable, data visible) and
 * acts as the self-enforcing registry of which endpoints still lack RLS tests.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RlsCoverageTest {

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
    }

    // ── Patterns tested in this class ─────────────────────────────────────────

    private static final Set<String> COVERED = Set.of(
            "/api/v1/users",
            "/api/v1/audit-log",
            "/api/v1/shipments/unlinked",
            "/api/v1/returns/pending",
            "/api/v1/returns/sessions",
            "/api/v1/returns/sessions/{sessionId}",
            "/api/v1/returns/analytics",
            "/api/v1/orders/daily-counts",
            "/api/v1/lookup",
            "/api/v1/fulfill/gather",
            "/api/v1/fulfill/print-batches/options",
            "/api/v1/fulfill/mode",
            "/api/v1/pack-sessions/{id}",
            "/api/v1/pack-sessions/summary",
            "/api/v1/fulfill/print-batches/today",
            // Unpack-order S2 — app_user isolation with a same-tenant positive control in PackedOrdersListTest.x1.
            "/api/v1/fulfill/packed",
            // ClickUp 123ru7v2cc2 repack banner — app_user isolation with a same-tenant positive control in RepackNeededTest.x1.
            "/api/v1/fulfill/repack-needed",
            // Non-Bosta couriers G2 — couriersSettings_crossTenantIsolated_withSameTenantPositiveControl below.
            "/api/v1/settings/couriers",
            "/api/v1/settings/couriers/catch-up/preview",
            // Non-Bosta couriers G3 — genericCarriers_crossTenantIsolated_withSameTenantPositiveControl below.
            "/api/v1/generic-shipments/carriers",
            // Flexible labeling slice 1 — labelCodeBatchPdf_crossTenantIsolated_withSameTenantPositiveControl below.
            "/api/v1/label-codes/batches/{id}/pdf",
            // Receiving import (slice 2b) — receivingImport_crossTenantIsolated_withSameTenantPositiveControl below.
            "/api/v1/receiving/import/template",
            // Flexible labeling slice 3 — tagStock_crossTenantIsolated_withSameTenantPositiveControl below.
            // Flexible labeling slice 8 — labelSettings_crossTenantIsolated_withSameTenantPositiveControl below.
            "/api/v1/label-settings",
            // Flexible labeling slice 6a — labelRuns_crossTenantIsolated_withSameTenantPositiveControl below.
            "/api/v1/label-runs",
            "/api/v1/label-runs/{id}",
            "/api/v1/label-runs/{id}/pdf",
            // Warehouse places S1 — places_crossTenantIsolated_withSameTenantPositiveControl below; app_user isolation
            // in WarehousePlacesTest.x1.
            "/api/v1/places",
            "/api/v1/places/{id}",
            // C2 Lookup Exchange — lookupExchange_crossTenantIsolated_withSameTenantPositiveControl below.
            "/api/v1/lookup-exchange/orders",
            "/api/v1/lookup-exchange/orders/{orderId}/returnables",
            // Warehouse places S2 — putAway_crossTenantIsolated_withSameTenantPositiveControl below; app_user isolation
            // in PutAwayTest.x1.
            "/api/v1/put-away/summary",
            "/api/v1/put-away/waiting",
            "/api/v1/put-away/places",
            "/api/v1/put-away/sessions",
            "/api/v1/put-away/sessions/{id}",
            // Warehouse places S3 — pickPlaces_crossTenantIsolated_withSameTenantPositiveControl below (HTTP + app_user).
            "/api/v1/fulfill/{orderId}/places",
            // Warehouse places S4 — putAwayLists_crossTenantIsolated_withSameTenantPositiveControl below (HTTP + app_user).
            "/api/v1/put-away/lists/{source}/{sourceId}",
            "/api/v1/put-away/sessions/{id}/list",
            // Warehouse places S5 — placesS5_crossTenantIsolated_withSameTenantPositiveControl below (HTTP + app_user).
            "/api/v1/place-counts/{id}",
            "/api/v1/places/where/{variantId}",
            // Places rollout — placesSettings_crossTenantIsolated_withSameTenantPositiveControl below.
            "/api/v1/places/settings",
            "/api/v1/receiving/sessions/{id}/factory/labels/{codeId}/pdf",
            "/api/v1/label-runs/{id}/report/csv",
            "/api/v1/label-runs/{id}/report/pdf",
            "/api/v1/tag-stock",
            "/api/v1/tag-stock/sessions/{id}",
            // Flexible labeling slice 7 — stockTakeUntaggedCounts_crossTenantIsolated_withSameTenantPositiveControl below.
            "/api/v1/stock-takes/sessions/{sessionId}/untagged-counts",
            // Non-Bosta couriers G4a — otherCouriersReturns_crossTenantIsolated_withSameTenantPositiveControl below.
            "/api/v1/tenant/portal-settings/other-couriers",
            // Returns portal fees F1 — customerFees_crossTenantIsolated_withSameTenantPositiveControl below.
            "/api/v1/tenant/portal-settings/customer-fees",
            "/api/v1/fulfill/print-jobs/latest",
            "/api/v1/fulfill/print-jobs/{jobId}",
            "/api/v1/fulfill/print-jobs/{jobId}/pdf",
            "/api/v1/fulfill/printed-not-packed",
            "/api/v1/pack-sessions/{sessionId}/summary",
            "/api/v1/catalog",
            "/api/v1/locations/shopify-junk-report",
            "/api/v1/shopify/inventory/reconcile",
            "/api/v1/stock-takes/sessions/{sessionId}/reconciliation",
            "/api/v1/stock-takes/sessions",
            "/api/v1/stock-takes/sessions/{sessionId}",
            "/api/v1/stock-takes/summary",
            // ClickUp 123ru7v3w65 — stockTakeOpenTransfers_crossTenantIsolated_withSameTenantPositiveControl below
            // (HTTP + app_user); also StockTakeMovedDuringCountTest.x1.
            "/api/v1/stock-takes/open-transfers",
            "/api/v1/transfers",
            "/api/v1/transfers/{transferId}",
            "/api/v1/transfers/returnable-pieces",
            "/api/v1/me",
            "/api/v1/onboarding/progress",
            "/api/v1/exceptions/count",
            "/api/v1/inventory/status-totals",
            "/api/v1/inventory/valuation",
            "/api/v1/orders/funnel",
            "/api/v1/orders/summary",
            "/api/v1/orders/counts",
            "/api/v1/inventory/throughput",
            "/api/v1/activity/recent",
            "/api/v1/exchanges",
            "/api/v1/exchanges/{id}",
            "/api/v1/exchanges/{id}/candidates",
            "/api/v1/exchanges/{id}/outbound-candidates",
            "/api/v1/refunds",
            "/api/v1/returns-exchanges",
            "/api/v1/returns-exchanges/counts",
            "/api/v1/returns/awaiting-scan",
            "/api/v1/return-requests",
            "/api/v1/return-requests/{id}",
            "/api/v1/return-requests/{id}/pickup-areas",
            "/api/v1/return-requests/{id}/refund-suggestion",
            "/api/v1/return-requests/{id}/refund-details",
            "/api/v1/return-requests/{id}/photos/{photoId}",
            "/api/v1/privacy/data-requests",
            "/api/v1/privacy/data-requests/{id}/export",
            "/api/v1/tenant/portal-settings",
            "/api/v1/tenant/portal-settings/logo",
            "/api/v1/tenant/bosta/return-locations",
            "/api/v1/variants",
            "/api/v1/overview/trends",
            "/api/v1/overview/late-to-pack",
            "/api/v1/overview/top-skus",
            // Analytics slices 1–2 (owner only) — analyticsSales* below; app_user isolation in
            // AnalyticsSalesTest / AnalyticsOutcomesTest
            "/api/v1/analytics/sales/variants",
            "/api/v1/analytics/sales/products",
            "/api/v1/analytics/sales/cities",
            // Analytics B1 (owner only) — analyticsSalesVariantsDaily_reflectSeededSoldLine below; app_user
            // isolation in AnalyticsB1Test
            "/api/v1/analytics/sales/variants/daily",
            // Analytics slice 3 (owner only) — analyticsMoney_reflectSeededSettledLeg below; app_user
            // isolation in AnalyticsMoneyTest
            "/api/v1/analytics/money/pipeline",
            "/api/v1/analytics/money/fees",
            "/api/v1/analytics/money/fees/extra",
            "/api/v1/analytics/money/stuck",
            "/api/v1/analytics/money/payouts",
            // Analytics slice 5 (owner only) — analyticsBreakdowns_reflectSeededOrder below; app_user
            // isolation in AnalyticsBreakdownsTest
            "/api/v1/analytics/revenue/summary",
            "/api/v1/analytics/revenue/breakdown",
            "/api/v1/analytics/revenue/discounts",
            "/api/v1/analytics/revenue/heatmap",
            "/api/v1/analytics/delivery/summary",
            "/api/v1/analytics/delivery/failure-reasons",
            "/api/v1/analytics/products/extras",
            // Analytics slice 7 (owner only) — analyticsFinances_reflectSeededOrder below; app_user
            // isolation in AnalyticsFinancesTest
            "/api/v1/analytics/orders",
            "/api/v1/analytics/orders/export.csv",
            "/api/v1/analytics/variants/{id}/orders",
            "/api/v1/analytics/alerts",
            "/api/v1/analytics/cash-forecast",
            // Analytics slice 4 (owner only) — analyticsStock_reflectSeededPiece below; app_user isolation
            // in AnalyticsStockTest
            "/api/v1/analytics/stock/summary",
            "/api/v1/analytics/stock/variants",
            "/api/v1/analytics/stock/restock",
            "/api/v1/analytics/settings",
            "/api/v1/analytics/pieces/{id}/history",
            "/api/v1/analytics/variants/{id}/pieces",
            "/api/v1/analytics/pieces",
            // Analytics slice 6 (owner only) — analyticsCustomers_reflectSeededOrder below; app_user isolation
            // in AnalyticsCustomersTest
            "/api/v1/analytics/customers/summary",
            "/api/v1/analytics/customers/top",
            "/api/v1/analytics/customers/by-governorate",
            "/api/v1/analytics/customers/cohorts",
            "/api/v1/analytics/customers/watch",
            // Analytics slice 10 (owner only) — analyticsProfitAndInventorySync_reflectSeededOrder below;
            // app_user isolation in AnalyticsInventorySyncTest
            "/api/v1/analytics/profit/summary",
            "/api/v1/analytics/profit/by-product-type",
            "/api/v1/analytics/profit/skus",
            "/api/v1/analytics/inventory-sync/status",
            "/api/v1/inventory/stock",
            "/api/v1/inventory/variants/{variantId}/breakdown",
            "/api/v1/inventory/breakdown",
            "/api/v1/inventory/pieces",
            "/api/v1/inventory/movements",
            // Q1 phone as scanner, per station — phoneScannerPairing_returnsOwnPairing below
            "/api/v1/station/pairings/current",
            "/api/v1/scan-pair/status",
            // Bazar POS B1 — bazarEvents_listDetailPrices_reflectSeededEvent below (TenantContext + RLS);
            // app_user isolation with a same-tenant positive control in BazarEventServiceTest.
            "/api/v1/bazar-events",
            "/api/v1/bazar-events/{eventId}",
            "/api/v1/bazar-events/{eventId}/prices",
            // Bazar POS B2 — bazarSales_list_reflectsSeededSale below; app_user isolation with a same-tenant
            // positive control in BazarSaleServiceTest.
            "/api/v1/bazar-events/{eventId}/sales",
            // Bazar POS B6 — bazarToday_reflectsSeededSale below; seller-role / tenant checks in
            // BazarTodayCustomerHttpTest.
            "/api/v1/bazar-events/{eventId}/today",
            // Bazar POS B3 — read-only piece lookup under TenantContext + RLS (findPiece / sales / transfer pieces
            // all tenant-scoped); another tenant's event → 404 and another tenant's piece → not found in
            // BazarReturnExchangeTest.lookup_*.
            "/api/v1/bazar-events/{eventId}/piece",
            // Bazar POS B4 — owner / manager only; every read is tenant-scoped under TenantContext + RLS (closes,
            // sales, payments); app_user isolation with a same-tenant positive control in
            // BazarDayCloseTest.rls_appUser_seesOnlyItsOwnCloses, another tenant's event → 404 in
            // BazarDayCloseTest.anotherTenantsEvent_isNotFound, worker 403 / flag off 404 in BazarDaysHttpTest.
            "/api/v1/bazar-events/{eventId}/days",
            "/api/v1/bazar-events/{eventId}/days/{day}/close-preview",
            // Bazar POS B5 — owner / manager only; every read under TenantContext + RLS (bazar tables, the event's
            // transfer); worker 403 / flag off 404 / another tenant's event 404 in BazarEndHttpTest.
            "/api/v1/bazar-events/{eventId}/leftovers",
            "/api/v1/bazar-events/{eventId}/report",
            "/api/v1/bazar-events/{eventId}/report/customers.csv",
            // Bazar U1b — orders CSV + report PDF, owner / manager only, every read under TenantContext + RLS:
            // the whole app as app_user in BazarReportDownloadsHttpAppUserTest (own data 200, worker 403, another
            // tenant's owner 404 with none of the event's data, no export audited).
            "/api/v1/bazar-events/{eventId}/report/orders.csv",
            "/api/v1/bazar-events/{eventId}/report.pdf",
            // Bazar POS B6b — every read under TenantContext + RLS (bazar_event_sellers / bazar_seller_invites / users);
            // another tenant's event → 404 and another tenant's worker → not found in BazarSellersTest.wrongTenant_isRefused,
            // app_user isolation with a same-tenant positive control in
            // BazarSellersTest.rls_appUser_seesOnlyItsOwnSellersAndInvites, worker 403 on the owner reads.
            "/api/v1/bazar-events/{eventId}/sellers",
            "/api/v1/bazar-events/{eventId}/sellers/candidates",
            "/api/v1/bazar-events/{eventId}/sellers/me",
            "/api/v1/bazar-events/{eventId}/sellers/roster",
            // Bazar POS B7 — catalog / price sheet: every read under TenantContext + RLS (bazar tables, products,
            // variants, transfer pieces); another tenant's event → 404 and a role outside seller_roles / a removed
            // seller → 403 in BazarSellByProductTest.whoMayUseIt_*, app_user isolation of the numbers table with a
            // same-tenant positive control in BazarSellByProductTest.rls_appUser_seesOnlyItsOwnNumbers.
            "/api/v1/bazar-events/{eventId}/catalog",
            "/api/v1/bazar-events/{eventId}/price-sheet.pdf",
            // Bazar POS B7d — stock at Main to send by count: TenantContext + RLS (pieces, variants, products,
            // bazar prices; committed through VariantStockService); another tenant's event → 404, worker → 403, and
            // app_user isolation of the pieces it counts with a same-tenant positive control in BazarSendByCountTest.
            "/api/v1/bazar-events/{eventId}/send-stock",
            // Bazar POS B7d-2 — untagged leftovers still out: TenantContext + RLS (transfer_pieces, pieces, variants,
            // products); another tenant's event → 404, a role outside seller_roles / a removed seller → 403 in
            // BazarBringBackByCountTest.p1_*, app_user isolation with a same-tenant positive control in its s1_.
            "/api/v1/bazar-events/{eventId}/bring-back-stock",
            // Bazar top-up (V245) — the open send batch: TenantContext + RLS (transfer_send_batches / _items, pieces,
            // variants, products); the whole app as app_user in BazarTopupHttpAppUserTest: owner / manager 200, worker
            // 403, another tenant's owner 404 and nothing changed.
            "/api/v1/bazar-events/{eventId}/batches/current",
            // Kashier billing S4 — the owner's plan and newest checkout: TenantContext + RLS (billing_subscriptions,
            // billing_charge_attempts, billing_plans); the whole app as app_user in
            // BillingFirstPaymentHttpAppUserTest.x1: another billing-on tenant's owner sees none of tenant A's active
            // subscription or attempts (its own empty state), with A's own data as the positive control.
            "/api/v1/billing",
            "/api/v1/billing/checkout/current",
            // Kashier billing S5b — the owner's payment history: TenantContext + RLS (billing_charge_attempts,
            // billing_periods, billing_receipts, billing_payment_methods); the whole app as app_user in
            // BillingReceiptsHttpAppUserTest.h1 (another tenant's owner gets an empty list while tenant A's owner sees
            // its 5 rows — the positive control; a manager 403) and h2 (app_user with no tenant / another tenant reads
            // 0 billing_receipts rows).
            "/api/v1/billing/payments",
            // Kashier billing S7a — plan-change status and quote: TenantContext + RLS (billing_subscriptions,
            // billing_charge_attempts, billing_plans); the whole app as app_user in
            // BillingPlanChangeHttpAppUserTest.i1 (tenant B's cancel never shows in A's status, each tenant's quote is
            // priced from its own plan, a manager 403).
            "/api/v1/billing/plan-change",
            "/api/v1/billing/plan-change/quote",
            // Kashier billing S7b — the "choose what to keep" view: TenantContext + RLS (users, locations, pieces,
            // billing_keep_selections, billing_subscriptions); the whole app as app_user in
            // PlanKeepHttpAppUserTest.k11 (tenant B's owner never sees A's users / locations / pieces, app_user with no
            // tenant reads 0 rows) and k10 (A's own view, the positive control).
            "/api/v1/billing/keep",
            // Free plan gate (V289) — the gate view, the held pieces and the keep-pieces picker: TenantContext + RLS
            // (billing_free_gates, users, locations, pieces, variants, billing_keep_piece_choices,
            // billing_keep_choice_variants / _scans); the whole app as app_user in FreeGateHttpAppUserTest.i1 (tenant
            // B's owner — even sending ?tenantId=A — never sees A's tenant, users, locations or variants; A's own
            // views are the positive control).
            "/api/v1/free-gate",
            "/api/v1/free-gate/held",
            "/api/v1/billing/keep/pieces"
    );

    // ── Patterns consciously excluded, with reasons ────────────────────────────

    private static final Map<String, String> EXEMPT = Map.ofEntries(
        // Deleted variants Part B — proven as app_user in its own whole-app test.
        Map.entry("/api/v1/variants/{id}/remap-candidates",
            "Part B: owner / manager, reads the caller's variants / pieces / claims under TenantContext + RLS in a " +
            "transaction; isolation proven with the WHOLE app on app_user in catalog.DeletedVariantsHttpAppUserTest"),
        // 2026-12-10 one-off Mystery kit void (MysteryKitVoidRunner) — remove with the runner.
        Map.entry("/api/v1/ops/mystery-kit-void",
            "one-off ops status (X-Ops-Secret, 404 unless TRACED_OPS_MYSTERY_KIT_VOID_ENABLED): returns the runner's " +
            "in-memory report for the hard-coded Soccer Corner run; no request-controlled tenant, no DB read"),
        // Bazar U1d — one boolean, no tenant rows returned.
        Map.entry("/api/v1/bazar-events/online-stock",
            "Bazar U1d: returns only {keep_available} (Main reconcile writes for the caller's store) — reads the " +
            "caller's own stores row in a read-only transaction under TenantContext + RLS; no tenant rows are returned"),
        // Wizard entry — no tenant data at all: a server setting (BAZAR_SIGNUP_ENABLED), unauthenticated, no DB read.
        Map.entry("/api/v1/public/signup-config",
            "public signup-page config: returns only the BAZAR_SIGNUP_ENABLED server setting — no DB read, no tenant data"),
        Map.entry("/api/v1/bazar-setup",
            "Bazar B9b guided setup: 404 unless bazar is on for the store (wizard entry); reads under TenantContext + RLS " +
            "(tenants.onboarding_prefs, receipts, pieces, catalog); app_user isolation with a same-tenant control in " +
            "BazarSetupTest.i1 (whole app as app_user), gate in BazarSetupTest.g1 / BazarSetupFlagOffTest"),
        Map.entry("/api/v1/bazar-setup/products",
            "Bazar B9b guided setup: 404 unless bazar is on for the store (wizard entry); reads under TenantContext + RLS " +
            "(tenants.onboarding_prefs, receipts, pieces, catalog); app_user isolation with a same-tenant control in " +
            "BazarSetupTest.i1 (whole app as app_user), gate in BazarSetupTest.g1 / BazarSetupFlagOffTest"),
        Map.entry("/api/v1/bazar-setup/lower",
            "Bazar B9b guided setup: 404 unless bazar is on for the store (wizard entry); reads under TenantContext + RLS " +
            "(tenants.onboarding_prefs, receipts, pieces, catalog); app_user isolation with a same-tenant control in " +
            "BazarSetupTest.i1 (whole app as app_user), gate in BazarSetupTest.g1 / BazarSetupFlagOffTest"),
        Map.entry("/api/v1/bazar-setup/lower.csv",
            "Bazar B9b guided setup: 404 unless bazar is on for the store (wizard entry); reads under TenantContext + RLS " +
            "(tenants.onboarding_prefs, receipts, pieces, catalog); app_user isolation with a same-tenant control in " +
            "BazarSetupTest.i1 (whole app as app_user), gate in BazarSetupTest.g1 / BazarSetupFlagOffTest"),
        Map.entry("/api/v1/exchanges/{id}/original-lines",
            "app_user HTTP isolation + positive control in ExchangeMultiItemHttpAppUserTest.h3"),
        Map.entry("/api/v1/exchanges/{id}/order-search",
            "app_user HTTP isolation + positive control in ExchangeOrderLinkHttpAppUserTest.x8"),
        Map.entry("/api/v1/tenant/shopify-returns-sync",
            "S5a: the caller's own tenant row only (switch, since, own stores' scopes); rollout-gated to tenants listed at " +
            "startup, so this class's runtime tenant always reads {visible:false}; cross-tenant isolation with a same-" +
            "tenant control is ShopifyReturnSyncTest.s2 (app_user, RLS on)"),
        Map.entry("/api/v1/setup/address/shopify-locations",
            "O2b: no tenant rows returned — the store's own Shopify location addresses, read live from Shopify; its DB reads " +
            "(main warehouse, store) run under RLS; covered by ShopifyAddressPrefillTest (app_user, RLS on)"),
        Map.entry("/api/v1/onboarding/receiving-suggestion",
            "O4: no tenant rows returned beyond one variant id of the caller's own catalog, read under RLS in its own " +
            "transaction; covered by ReceivingSuggestionTest (app_user, RLS on)"),
            entry("/api/v1/scan-helpers/{context}",
                    "capability-gated: 404 for every real tenant (the only kind this class seeds) — " +
                    "candidates, the gate and RLS are covered by ScanHelpersTest h2/h3/h6 (h6 on app_user)"),
            entry("/api/v1/tenant/portal-settings/customer-fees/areas",
                    "reference data only — Bosta city / district names from the global bosta_districts table, " +
                    "no tenant rows (404 while the F1 settings are hidden)"),
            entry("/api/v1/health",
                    "no DB query — returns static UP status"),
            entry("/api/v1/portal/{slug}/config",
                    "public returns portal, slug-resolved via hatch #14 then TenantContext.runAs + RLS; " +
                    "returns no tenant data beyond the store name, window days and static reason codes " +
                    "(covered by PortalLookupTest / PortalLookupRlsTest)"),
            entry("/api/v1/portal/{slug}/logo",
                    "public returns portal, slug-resolved via hatch #14 then TenantContext.runAs + RLS (same as " +
                    "/config); returns only that tenant's current uploaded logo, read through its tenant row " +
                    "(covered by PortalLogoTest p1 / x1 / x2 / c1)"),
            entry("/api/v1/station/relay-stream",
                    "Q1 Server-Sent Events stream (text/event-stream, held open) — not a JSON GET this " +
                    "class can seed and read; served only to the pairing's own worker and tenant-isolated, " +
                    "proven as app_user with a same-tenant positive control by StationPhoneTest." +
                    "relayStream_isolation_asAppUser_otherTenantsPairingRefused_otherTenantsEventsNeverDelivered " +
                    "(another tenant's tablet id → 409 NO_PAIRING; no event of another tenant's pairing is ever delivered)"),
            entry("/api/v1/scan-pair/scan/{eventId}",
                    "S6 public phone endpoint (no login; X-Device-Secret resolved via hatch #15, then that " +
                    "pairing's tenant for the request + RLS); returns one relay event's status/message, only " +
                    "for the caller's own pairing — proven as app_user with a same-tenant positive control by " +
                    "StationPhoneTest.wholeFlowAsAppUser_grantsSuffice_tenantIsolated_withSameTenantPositiveControl"),
            entry("/api/v1/portal/{slug}/districts",
                    "public returns portal, token-gated (the lookup token must carry the slug's tenant, " +
                    "else 401); returns reference data only — Bosta districts of one city from the global " +
                    "bosta_districts table, no tenant rows and no street address (covered by PortalCustomAddressTest)"),
            entry("/api/v1/portal/{slug}/catalogue",
                    "public returns portal, token-gated (the lookup token must carry the slug's tenant, else 401); " +
                    "404 unless fees are on and the store allows a different product; reads run under the token's " +
                    "tenant (runAs + RLS) — another tenant's products are never offered (PortalExchangePricingTest.x1)"),
            entry("/api/v1/orders",
                    "uses tx.execute(); empty valid for new tenant; covered by FulfillTest"),
            entry("/api/v1/orders/{orderId}",
                    "single-entity GET; uses tx.execute(); covered by FulfillTest"),
            entry("/api/v1/orders/{orderId}/timeline",
                    "single-entity GET; uses tx.execute(); RLS-covered by " +
                    "OrderStatusListDetailParityTest's real app_user same-tenant positive " +
                    "control + cross-tenant negative control (stronger than this class's " +
                    "own BYPASSRLS pattern for a genuinely RLS-sensitive read)"),
            entry("/api/v1/return-requests/{id}/approve-together",
                    "merge exchange requests S1 (2026-12-01); ReturnRequestService @Transactional(readOnly) + " +
                    "TenantContext.require(); RLS-covered by MergeExchangeRequestsTest.x1's real app_user cross-tenant " +
                    "negative control (another tenant's request never in the same-order facts) + same-tenant positive control"),
            entry("/api/v1/orders/{orderId}/untracked-arrivals",
                    "Bug 2 (2026-11-16); UntrackedArrivalUndoService @Transactional + TenantContext.require(); empty valid " +
                    "for new tenant; RLS-covered by UntrackedArrivalUndoTest's real app_user same-tenant positive control + " +
                    "cross-tenant negative control"),
            entry("/api/v1/orders/{orderId}/notes",
                    "delegates to OrderNotesService (@Transactional); RLS-covered by " +
                    "OrderStatusListDetailParityTest's real app_user same-tenant positive " +
                    "control + cross-tenant negative control, same pattern as timeline above"),
            entry("/api/v1/fulfill/queue",
                    "uses tx.execute(); empty valid for new tenant"),
            entry("/api/v1/fulfill/waiting-for-release",
                    "S3c; @Transactional + TenantContext.require(); empty valid for new tenant; RLS-covered by " +
                    "ShadowPickPackTest.q8's real app_user same-tenant positive control + cross-tenant negative control"),
            entry("/api/v1/fulfill/exchanges-to-map",
                    "2026-11-16; @Transactional + TenantContext.require(); empty valid for new tenant; RLS-covered by " +
                    "PreConnectPickPackAppUserTest's real app_user same-tenant positive control + cross-tenant negative control"),
            entry("/api/v1/fulfill/queue/awaiting-waybill-count",
                    "@Transactional + TenantContext.require(); zero valid for new tenant; " +
                    "tenant scoping covered by AwaitingWaybillCountTest"),
            entry("/api/v1/fulfill/{orderId}",
                    "single-entity GET; uses tx.execute()"),
            entry("/api/v1/inventory/summary",
                    "uses tx.execute(); all-zeros is valid initial state"),
            entry("/api/v1/pieces",
                    "uses tx.execute(); empty valid for new tenant"),
            entry("/api/v1/locations",
                    "uses tx.execute(); covered by LocationTest"),
            entry("/api/v1/receiving/sessions",
                    "uses tx.execute(); empty valid for new tenant"),
            entry("/api/v1/receiving/sessions/{sessionId}",
                    "single-entity GET; uses tx.execute()"),
            entry("/api/v1/receiving/sessions/{sessionId}/labels",
                    "PDF response, not a JSON RLS-gated list"),
            entry("/api/v1/receiving/sessions/{sessionId}/variants/{variantId}/labels",
                    "PDF response, not a JSON RLS-gated list"),
            entry("/api/v1/receiving/sessions/{sessionId}/pieces",
                    "scoped to session; uses tx.execute()"),
            entry("/api/v1/receiving/variants/search",
                    "search requires ?q= param; empty result is valid"),
            entry("/api/v1/receiving/return-source",
                    "S1b: requires ?key=; single source by id — cross-tenant 404 + same-tenant positive control in ShopifyRestockedUnitsTest.d8"),
            entry("/api/v1/pickup-sessions",
                    "uses tx.execute(); empty valid for new tenant"),
            entry("/api/v1/pickup-sessions/{id}",
                    "single-entity GET; uses tx.execute()"),
            entry("/api/v1/pickup-sessions/{id}/manifest",
                    "single-entity GET; uses tx.execute()"),
            entry("/api/v1/blocklist",
                    "uses tx.execute(); empty blocklist is the normal initial state"),
            entry("/api/v1/exceptions",
                    "uses tx.execute(); empty valid for new tenant"),
            entry("/api/v1/exceptions/resolutions",
                    "static enum list — no RLS table query"),
            entry("/api/v1/shopify/stores",
                    "uses tx.execute(); empty valid for tenant with no stores"),
            entry("/api/v1/shopify/stores/{storeId}/status",
                    "single-entity GET; uses tx.execute()"),
            entry("/api/v1/shopify-inventory/adjustments",
                    "uses tx.execute(); empty valid for no syncs"),
            entry("/api/v1/shopify-inventory/adjustments/export.csv",
                    "CSV download, not a JSON list"),
            entry("/api/v1/embedded/onboarding/prefill",
                    "Build D: tenantless SHOPIFY_ONBOARDING principal (verified session token, shop from its dest " +
                    "claim); reads no tenant data — refuses a shop any tenant owns (409) and returns only the " +
                    "store's own name / contact email from Shopify. Covered by EmbeddedOnboardingTest (app_user)"),
            entry("/api/v1/embedded/inventory/summary",
                    "uses embedded token auth; delegates to covered services"),
            entry("/api/v1/embedded/orders/daily-counts",
                    "uses embedded token auth; delegates to covered services"),
            entry("/api/v1/embedded/stores/status",
                    "connection status, not an RLS-gated list"),
            entry("/api/v1/embedded/exceptions",
                    "uses embedded token auth; delegates to covered services"),
            entry("/api/v1/embedded/orders/funnel",
                    "uses embedded token auth; cross-tenant isolation asserted by " +
                    "EmbeddedIntegrationTest's seeded tenant-A/tenant-B funnel-count tests " +
                    "(real HTTP + full filter chain, stronger than this class's BYPASSRLS pattern)"),
            entry("/api/v1/embedded/overview/late-to-pack",
                    "uses embedded token auth; cross-tenant isolation asserted by " +
                    "EmbeddedIntegrationTest's seeded tenant-A/tenant-B late-to-pack tests " +
                    "(real HTTP + full filter chain, stronger than this class's BYPASSRLS pattern)"),
            entry("/api/v1/embedded/orders/list",
                    "uses embedded token auth; cross-tenant isolation asserted by " +
                    "EmbeddedIntegrationTest's seeded tenant-A/tenant-B orders/list tests " +
                    "(real HTTP + full filter chain, stronger than this class's BYPASSRLS pattern)"),
            entry("/api/v1/tenant/settings",
                    "single tenant config row — not a list"),
            entry("/api/v1/connections",
                    "connection status; uses tx.execute()"),
            entry("/api/v1/onboarding/status",
                    "onboarding state — not a list"),
            entry("/api/v1/setup/address",
                    "onboarding gate: the tenant's own main-warehouse address + static governorate list — "
                    + "not a list; tenant scoping asserted as app_user by OnboardingGateTest"),
            entry("/api/v1/embedded/setup",
                    "onboarding gate step for the embedded tenant — a single value, not a list"),
            entry("/api/v1/bosta/sync/status",
                    "connection status — not an RLS list"),
            entry("/api/v1/bosta/pickup/manifest/{pickupId}",
                    "single-entity GET; uses tx.execute()"),
            entry("/api/v1/returns/pieces/{pieceId}/label",
                    "label bytes — single-entity GET, not a list"),
            entry("/api/v1/test/probe",
                    "test-only probe controller (src/test/java); not a production endpoint"),
            entry("/api/v1/station/roster",
                    "isAuthenticated() by design (worker-token-callable); multi-tenant " +
                    "isolation + locked-flag covered by StationRosterTest")
    );

    // ── Spring / HTTP wiring ──────────────────────────────────────────────────

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtService jwtService;
    @Autowired @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;
    @MockBean ShopifyGateway shopifyGateway;
    @MockBean ShopifyTokenProvider tokenProvider;
    @MockBean BostaV2Client bostaV2;
    @Autowired EncryptionService encryption;
    @Autowired com.traceability.portal.RefundDetailsCipher refundCipher;
    @Autowired org.springframework.security.crypto.password.PasswordEncoder passwordEncoder;

    // ── Per-class shared state ────────────────────────────────────────────────

    String  ownerToken;
    UUID    tenantId;
    UUID    ownerUserId;
    UUID    storeId;
    UUID    productId;
    UUID    variantId;
    UUID    locationId;

    @BeforeAll
    void setup() {
        SignupRequest req = new SignupRequest(
                "Coverage Co", "cov_owner", "cov@test.com", "01012345678", "Password99!", true);
        ResponseEntity<TokenResponse> resp = rest.postForEntity(
                base() + "/api/v1/auth/signup", req, TokenResponse.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        ownerToken = resp.getBody().accessToken();
        tenantId   = UUID.fromString((String) jwtService.verify(ownerToken).getClaim("tenant"));
        ownerUserId = jdbc.queryForObject(
                "SELECT id FROM users WHERE tenant_id = ? AND role = 'owner'",
                UUID.class, tenantId);

        // Seed product hierarchy used by piece-related COVERED tests
        storeId    = UUID.randomUUID();
        productId  = UUID.randomUUID();
        variantId  = UUID.randomUUID();
        jdbc.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status) " +
                    "VALUES (?, ?, 'shopify', 'cov-test.myshopify.com', 'disconnected')",
                    storeId, tenantId);
        jdbc.update("INSERT INTO products (id, tenant_id, store_id, external_id, title, status) " +
                    "VALUES (?, ?, ?, 'P-CVG', 'Coverage Widget', 'active')",
                    productId, tenantId, storeId);
        jdbc.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku) " +
                    "VALUES (?, ?, ?, 'V-CVG', 'Default', 'CVG-001')",
                    variantId, tenantId, productId);
        // Reuse the fulfillment location signup already seeded (AuthRepository.
        // createTenantWithOwner sets is_fulfillment=true on it) rather than inserting a
        // second one — V61 enforces exactly one is_fulfillment=true location per tenant.
        locationId = jdbc.queryForObject(
                "SELECT id FROM locations WHERE tenant_id = ? AND is_fulfillment = true LIMIT 1",
                UUID.class, tenantId);
    }

    @BeforeEach
    void cleanPerTest() {
        jdbc.update("DELETE FROM audit_log               WHERE tenant_id = ?", tenantId);
        jdbc.update("DELETE FROM unlinked_bosta_deliveries WHERE tenant_id = ?", tenantId);
        // return_session_items/return_sessions before pieces — FK references pieces(id),
        // a leftover row here would abort the "DELETE FROM pieces" below.
        jdbc.update("DELETE FROM return_session_items    WHERE tenant_id = ?", tenantId);
        jdbc.update("DELETE FROM return_sessions         WHERE tenant_id = ?", tenantId);
        jdbc.update("DELETE FROM piece_events            WHERE tenant_id = ?", tenantId);
        jdbc.update("DELETE FROM allocations             WHERE tenant_id = ?", tenantId);
        jdbc.update("DELETE FROM pieces                  WHERE tenant_id = ?", tenantId);
        jdbc.update("DELETE FROM shipments               WHERE tenant_id = ?", tenantId);
        // exchanges.outbound_order_id FKs to orders — delete exchanges first.
        jdbc.update("DELETE FROM exchanges               WHERE tenant_id = ?", tenantId);
        jdbc.update("DELETE FROM return_request_items    WHERE tenant_id = ?", tenantId);
        jdbc.update("DELETE FROM return_requests         WHERE tenant_id = ?", tenantId);
        jdbc.update("DELETE FROM order_items             WHERE tenant_id = ?", tenantId);
        jdbc.update("DELETE FROM orders                  WHERE tenant_id = ?", tenantId);
        jdbc.update("DELETE FROM receipts                WHERE tenant_id = ?", tenantId);
    }

    @AfterAll
    void teardown() {
        jdbc.update("DELETE FROM variants WHERE tenant_id = ?", tenantId);
        jdbc.update("DELETE FROM products WHERE tenant_id = ?", tenantId);
        jdbc.update("DELETE FROM stores   WHERE tenant_id = ?", tenantId);
    }

    // ── Coverage audit ────────────────────────────────────────────────────────

    /**
     * Fails the build when a new GET /api/ endpoint is added without being
     * placed in COVERED (test in this class) or EXEMPT (written reason above).
     */
    @Test
    void coverageAudit_allGetEndpointsAreCoveredOrExempt() {
        Set<String> discovered = discoverApiGetPatterns();

        Set<String> allowlisted = new HashSet<>();
        allowlisted.addAll(COVERED);
        allowlisted.addAll(EXEMPT.keySet());

        Set<String> uncovered = discovered.stream()
                .filter(p -> !allowlisted.contains(p))
                .collect(Collectors.toSet());

        assertThat(uncovered)
                .as("New GET endpoints must be added to COVERED (with a @Test here) or EXEMPT " +
                    "(with a reason in the EXEMPT map). Uncovered: %s", uncovered)
                .isEmpty();
    }

    private Set<String> discoverApiGetPatterns() {
        return handlerMapping.getHandlerMethods().entrySet().stream()
                .filter(e -> {
                    var methods = e.getKey().getMethodsCondition().getMethods();
                    return methods.contains(RequestMethod.GET);
                })
                .flatMap(e -> e.getKey().getPatternValues().stream())
                .filter(p -> p.startsWith("/api/"))
                .collect(Collectors.toSet());
    }

    // ── COVERED tests ─────────────────────────────────────────────────────────

    @Test
    void users_listReturnsOwnUser() {
        ResponseEntity<List> resp = get("/api/v1/users", List.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(resp.getBody()).isNotEmpty();
    }

    @Test
    void me_returnsOwnIdentity() {
        ResponseEntity<Map> resp = get("/api/v1/me", Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(resp.getBody().get("name")).isEqualTo("cov_owner");
        assertThat(resp.getBody().get("email")).isEqualTo("cov@test.com");
        assertThat(resp.getBody().get("role")).isEqualTo("owner");
    }

    @Test
    void onboardingProgress_derivesFromOwnTenantRows() {
        // Onboarding O1: a finalized receipt of this tenant shows as first_receiving done.
        jdbc.update("INSERT INTO receipts (tenant_id, location_id, status, finalized_at) " +
                    "SELECT ?, id, 'finalized', now() FROM locations WHERE tenant_id = ? LIMIT 1",
            tenantId, tenantId);
        ResponseEntity<Map> resp = get("/api/v1/onboarding/progress", Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> steps = (List<Map<String, Object>>) resp.getBody().get("steps");
        assertThat(steps).extracting(s -> s.get("key"))
            .containsExactly("shopify", "address", "first_receiving", "courier", "test_label");
        assertThat(steps).filteredOn(s -> "first_receiving".equals(s.get("key")))
            .extracting(s -> s.get("done")).containsExactly(true);
    }

    @Test
    void exceptionsCount_returnsSeededCount() {
        jdbc.update(
            "INSERT INTO orders (tenant_id, store_id, external_id, number, status, " +
            "    payment_method, placed_at, on_hold, hold_reason) " +
            "VALUES (?, ?, 'EXT-CVG-EXC-COUNT', '#CVG-EXC-COUNT', 'new'::order_status, " +
            "    'cod', now(), true, 'Blocked customer')",
            tenantId, storeId);

        ResponseEntity<Map> resp = get("/api/v1/exceptions/count", Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((Number) resp.getBody().get("count")).intValue()).isGreaterThanOrEqualTo(1);
    }

    @Test
    void auditLog_returnsSeededEntry() {
        jdbc.update("INSERT INTO audit_log (tenant_id, actor_user_id, action) " +
                    "VALUES (?, ?, 'user_login')", tenantId, ownerUserId);

        ResponseEntity<Map> resp = get("/api/v1/audit-log", Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        List<?> items = (List<?>) resp.getBody().get("items");
        assertThat(items).isNotEmpty();
    }

    @Test
    void shipmentsUnlinked_returnsSeededRow() {
        jdbc.update("INSERT INTO unlinked_bosta_deliveries " +
                    "(tenant_id, tracking_number, bosta_state_code, bosta_order_type) " +
                    "VALUES (?, 'TN-CVG-001', 45, 'normal')", tenantId);

        ResponseEntity<List> resp = get("/api/v1/shipments/unlinked", List.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(resp.getBody()).isNotEmpty();
    }

    @Test
    void exchanges_returnsSeededNeedsMappingRow() {
        jdbc.update("INSERT INTO exchanges (tenant_id, tracking_number, status, raw) " +
                    "VALUES (?, 'TN-CVG-EXC-001', 'needs_mapping', '{}'::jsonb)", tenantId);

        ResponseEntity<List> resp = get("/api/v1/exchanges?status=needs_mapping", List.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(resp.getBody()).isNotEmpty();
    }

    @Test
    void exchangeDetail_returnsWidenedFields_notOutboundOrderId() {
        UUID exchangeId = UUID.randomUUID();
        jdbc.update("INSERT INTO exchanges (id, tenant_id, tracking_number, status, raw) " +
                    "VALUES (?, ?, 'TN-CVG-EXC-DETAIL', 'needs_mapping', '{}'::jsonb)",
                    exchangeId, tenantId);

        ResponseEntity<Map> resp = get("/api/v1/exchanges/" + exchangeId, Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(resp.getBody().get("status")).isEqualTo("needs_mapping");
        assertThat(resp.getBody().get("matched_order_id")).isNull();
        assertThat(resp.getBody().containsKey("outbound_order_id"))
            .as("labelling guard: outbound_order_id must never be surfaced as 'the mapped order'")
            .isFalse();
    }

    @Test
    void exchangeCandidates_returnsPhoneMatchedDeliveredPiece() {
        UUID orderId = UUID.randomUUID();
        String pieceId = UlidGenerator.generate();
        UUID exchangeId = UUID.randomUUID();
        jdbc.update("INSERT INTO orders (id, tenant_id, store_id, external_id, number, status, " +
                    "    customer_name, customer_phone, payment_method, placed_at, on_hold) " +
                    "VALUES (?, ?, ?, 'EXT-CVG-CAND', '#CVG-CAND', 'new'::order_status, " +
                    "    'Cov Candidate', '01099998888', 'cod', now(), false)",
                    orderId, tenantId, storeId);
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, " +
                    "    current_order_id, last_event_at) " +
                    "VALUES (?, ?, ?, ?, 'P' || LPAD((abs(hashtext(?)) % 999999 + 1)::text, 6, '0'), " +
                    "        'delivered'::piece_status, ?, now())",
                    pieceId, tenantId, variantId, "PC-" + pieceId, pieceId, orderId);
        jdbc.update("INSERT INTO exchanges (id, tenant_id, tracking_number, status, raw) " +
                    "VALUES (?, ?, 'TN-CVG-EXC-CAND', 'mapped', ?::jsonb)",
                    exchangeId, tenantId, "{\"receiver\":{\"phone\":\"01099998888\"}}");

        ResponseEntity<List> resp = get("/api/v1/exchanges/" + exchangeId + "/candidates", List.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> body = resp.getBody();
        assertThat(body).anyMatch(c -> pieceId.equals(c.get("pieceId")));
    }

    @Test
    void exchangeOutboundCandidates_resolvesExactAgainstSeededCatalogVariant() {
        UUID exchangeId = UUID.randomUUID();
        jdbc.update("INSERT INTO exchanges (id, tenant_id, tracking_number, status, " +
                    "    outbound_description, raw) " +
                    "VALUES (?, ?, 'TN-CVG-EXC-OUTCAND', 'needs_mapping', " +
                    "        'Default coverage widget', '{}'::jsonb)",
                    exchangeId, tenantId);

        ResponseEntity<Map> resp = get("/api/v1/exchanges/" + exchangeId + "/outbound-candidates", Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(resp.getBody().get("classification")).isEqualTo("EXACT");
        assertThat(resp.getBody().get("committedVariantId")).isEqualTo(variantId.toString());
    }

    @Test
    void refundsList_returnsSeededCrpReturnLeg() {
        UUID orderId = UUID.randomUUID();
        jdbc.update("INSERT INTO orders (id, tenant_id, store_id, external_id, number, status, " +
                    "    customer_name, customer_phone, payment_method, placed_at, on_hold) " +
                    "VALUES (?, ?, ?, 'EXT-CVG-RFD', '#CVG-RFD', 'new'::order_status, " +
                    "    'Cov Refund', '01055556666', 'cod', now(), false)",
                    orderId, tenantId, storeId);
        jdbc.update("INSERT INTO shipments (tenant_id, order_id, provider, tracking_number, " +
                    "    internal_state, shipment_leg) " +
                    "VALUES (?, ?, 'bosta', 'TN-CVG-RFD-001', 'delivered'::shipment_internal_state, 'return')",
                    tenantId, orderId);

        ResponseEntity<List> resp = get("/api/v1/refunds", List.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> body = resp.getBody();
        assertThat(body).anyMatch(r -> "TN-CVG-RFD-001".equals(r.get("tracking_number")));
    }

    @Test
    void returnsAwaitingScan_returnsSeededReturnedLeg_crossTenantIsolated() {
        UUID orderId = UUID.randomUUID();
        jdbc.update("INSERT INTO orders (id, tenant_id, store_id, external_id, number, status, " +
                    "    payment_method, placed_at, on_hold) " +
                    "VALUES (?, ?, ?, 'EXT-CVG-AWS', '#CVG-AWS', 'delivered'::order_status, 'cod', now(), false)",
                    orderId, tenantId, storeId);
        jdbc.update("INSERT INTO shipments (tenant_id, order_id, provider, tracking_number, " +
                    "    internal_state, shipment_leg, returned_at) " +
                    "VALUES (?, ?, 'bosta', '5550001001', 'returned'::shipment_internal_state, 'return', now())",
                    tenantId, orderId);

        UUID otherTenant = UUID.randomUUID();
        UUID otherStore  = UUID.randomUUID();
        UUID otherOrder  = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name) VALUES (?, 'Cov Other')", otherTenant);
        jdbc.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status) " +
                    "VALUES (?, ?, 'shopify', 'cov-aws-other.myshopify.com', 'disconnected')", otherStore, otherTenant);
        jdbc.update("INSERT INTO orders (id, tenant_id, store_id, external_id, number, status, " +
                    "    payment_method, placed_at, on_hold) " +
                    "VALUES (?, ?, ?, 'EXT-CVG-AWS-B', '#CVG-AWS-B', 'delivered'::order_status, 'cod', now(), false)",
                    otherOrder, otherTenant, otherStore);
        jdbc.update("INSERT INTO shipments (tenant_id, order_id, provider, tracking_number, " +
                    "    internal_state, shipment_leg, returned_at) " +
                    "VALUES (?, ?, 'bosta', '5550001002', 'returned'::shipment_internal_state, 'return', now())",
                    otherTenant, otherOrder);
        try {
            ResponseEntity<Map> resp = get("/api/v1/returns/awaiting-scan", Map.class);
            assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> items = (List<Map<String, Object>>) resp.getBody().get("items");
            assertThat(items).as("same-tenant positive control")
                .anyMatch(r -> "5550001001".equals(r.get("trackingNumber")));
            assertThat(items).as("other tenant's returned leg must never appear")
                .noneMatch(r -> "5550001002".equals(r.get("trackingNumber")));
            assertThat(resp.getBody().get("count")).isEqualTo(1);
        } finally {
            jdbc.update("DELETE FROM shipments WHERE tenant_id = ?", otherTenant);
            jdbc.update("DELETE FROM orders    WHERE tenant_id = ?", otherTenant);
            jdbc.update("DELETE FROM stores    WHERE tenant_id = ?", otherTenant);
            jdbc.update("DELETE FROM tenants   WHERE id = ?", otherTenant);
        }
    }

    @Test
    void couriersSettings_crossTenantIsolated_withSameTenantPositiveControl() {
        // Non-Bosta couriers G2: Settings → Couriers and the catch-up preview read only the caller's tenant.
        jdbc.update("UPDATE tenants SET generic_default_carrier = 'Cov-A Express' WHERE id = ?", tenantId);
        UUID mine = UUID.randomUUID();
        jdbc.update("INSERT INTO orders (id, tenant_id, store_id, external_id, number, status, placed_at, on_hold) " +
                    "VALUES (?, ?, ?, 'EXT-CVG-GEN-A', '#CVG-GEN-A', 'new'::order_status, now(), false)",
                    mine, tenantId, storeId);
        jdbc.update("INSERT INTO order_fulfillment_tracking (tenant_id, order_id, tracking_number, carrier_raw, " +
                    "carrier_class, shopify_fulfillment_id, fulfillment_status) " +
                    "VALUES (?, ?, 'MYCOVA01', 'Mylerz', 'other_known', 'F-CVG-A', 'success')", tenantId, mine);

        UUID otherTenant = UUID.randomUUID(), otherStore = UUID.randomUUID(), otherOrder = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name, generic_courier_enabled, generic_default_carrier) " +
                    "VALUES (?, 'Cov Other', true, 'Cov-B Express')", otherTenant);
        jdbc.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status) " +
                    "VALUES (?, ?, 'shopify', 'cov-gen-other.myshopify.com', 'disconnected')", otherStore, otherTenant);
        jdbc.update("INSERT INTO orders (id, tenant_id, store_id, external_id, number, status, placed_at, on_hold) " +
                    "VALUES (?, ?, ?, 'EXT-CVG-GEN-B', '#CVG-GEN-B', 'new'::order_status, now(), false)",
                    otherOrder, otherTenant, otherStore);
        jdbc.update("INSERT INTO order_fulfillment_tracking (tenant_id, order_id, tracking_number, carrier_raw, " +
                    "carrier_class, shopify_fulfillment_id, fulfillment_status) " +
                    "VALUES (?, ?, 'WJCOVB01', 'Wijha', 'other_known', 'F-CVG-B', 'success')", otherTenant, otherOrder);
        try {
            ResponseEntity<Map> settings = get("/api/v1/settings/couriers", Map.class);
            assertThat(settings.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(settings.getBody().get("defaultCarrier")).as("same-tenant positive control").isEqualTo("Cov-A Express");
            assertThat(settings.getBody().get("enabled")).as("own switch, not the other tenant's").isEqualTo(false);
            assertThat(settings.getBody().toString()).as("other tenant's settings never visible").doesNotContain("Cov-B Express");

            ResponseEntity<Map> preview = get("/api/v1/settings/couriers/catch-up/preview?days=3", Map.class);
            assertThat(preview.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(preview.getBody().get("wouldCreate")).as("own order only").isEqualTo(1);
            assertThat((Map<Object, Object>) preview.getBody().get("byCarrier")).as("same-tenant positive control")
                .containsEntry("Mylerz", (Object) 1).doesNotContainKey("Wijha");
        } finally {
            jdbc.update("UPDATE tenants SET generic_default_carrier = NULL WHERE id = ?", tenantId);
            jdbc.update("DELETE FROM order_fulfillment_tracking WHERE tenant_id IN (?, ?)", tenantId, otherTenant);
            jdbc.update("DELETE FROM orders  WHERE id IN (?, ?)", mine, otherOrder);
            jdbc.update("DELETE FROM stores  WHERE tenant_id = ?", otherTenant);
            jdbc.update("DELETE FROM tenants WHERE id = ?", otherTenant);
        }
    }

    @Test
    void placesSettings_crossTenantIsolated_withSameTenantPositiveControl() {
        // Places rollout: Settings › Places "Use places in this store" reads the caller's tenant row and its own
        // shelves / boxes only — another tenant's switch and its set-up places never show through.
        UUID otherTenant = UUID.randomUUID(), otherLoc = UUID.randomUUID(), otherZone = UUID.randomUUID();
        UUID otherRack = UUID.randomUUID(), otherShelf = UUID.randomUUID();
        jdbc.update("UPDATE tenants SET places_enabled = false WHERE id = ?", tenantId);
        jdbc.update("INSERT INTO tenants (id, name, places_enabled) VALUES (?, 'Cov Rollout Other', true)", otherTenant);
        jdbc.update("INSERT INTO locations (id, tenant_id, name, is_fulfillment) VALUES (?, ?, 'Cov Rollout WH', true)", otherLoc, otherTenant);
        jdbc.update("INSERT INTO bins (id, tenant_id, location_id, kind, code, scan_code) VALUES (?, ?, ?, 'zone', 'ROTHEIRS', 'Q932001')",
                    otherZone, otherTenant, otherLoc);
        jdbc.update("INSERT INTO bins (id, tenant_id, location_id, kind, parent_id, parent_kind, code, scan_code) " +
                    "VALUES (?, ?, ?, 'rack', ?, 'zone', 'ROTHEIRS-R01', 'Q932002')", otherRack, otherTenant, otherLoc, otherZone);
        jdbc.update("INSERT INTO bins (id, tenant_id, location_id, kind, parent_id, parent_kind, code, scan_code) " +
                    "VALUES (?, ?, ?, 'shelf', ?, 'rack', 'ROTHEIRS-R01-S1', 'Q932003')", otherShelf, otherTenant, otherLoc, otherRack);
        try {
            ResponseEntity<Map> off = get("/api/v1/places/settings", Map.class);
            assertThat(off.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(off.getBody()).as("the other tenant's switch and shelf never show through")
                .containsEntry("enabled", false).containsEntry("setUp", false);
            jdbc.update("UPDATE tenants SET places_enabled = true WHERE id = ?", tenantId);
            assertThat(get("/api/v1/places/settings", Map.class).getBody()).as("same-tenant positive control")
                .containsEntry("enabled", true).containsEntry("setUp", false);

            var appDs = new com.traceability.tenancy.TenantAwareDataSource(
                new org.springframework.jdbc.datasource.DriverManagerDataSource(POSTGRES.getJdbcUrl(), "app_user", "testpw"));
            var appJdbc = new JdbcTemplate(appDs);
            var tx = new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(appDs));
            Boolean otherSwitch = com.traceability.tenancy.TenantContext.runAs(tenantId,
                () -> tx.execute(st -> com.traceability.places.Places.enabled(appJdbc, otherTenant)));
            Boolean otherShelfSeen = com.traceability.tenancy.TenantContext.runAs(tenantId,
                () -> tx.execute(st -> com.traceability.places.Places.setUp(appJdbc, otherTenant, otherLoc)));
            Boolean ownShelfSeen = com.traceability.tenancy.TenantContext.runAs(otherTenant,
                () -> tx.execute(st -> com.traceability.places.Places.setUp(appJdbc, otherTenant, otherLoc)));
            assertThat(otherSwitch).as("app_user: another tenant's switch reads as off").isFalse();
            assertThat(otherShelfSeen).as("app_user: another tenant's shelf is invisible").isFalse();
            assertThat(ownShelfSeen).as("app_user: positive control — the other tenant sees its own shelf").isTrue();
        } finally {
            jdbc.update("UPDATE tenants SET places_enabled = false WHERE id = ?", tenantId);
            jdbc.update("DELETE FROM bins WHERE tenant_id = ? AND kind = 'shelf'", otherTenant);
            jdbc.update("DELETE FROM bins WHERE tenant_id = ? AND kind = 'rack'", otherTenant);
            jdbc.update("DELETE FROM bins WHERE tenant_id = ?", otherTenant);
            jdbc.update("DELETE FROM locations WHERE tenant_id = ?", otherTenant);
            jdbc.update("DELETE FROM tenants WHERE id = ?", otherTenant);
        }
    }

    @Test
    void otherCouriersReturns_crossTenantIsolated_withSameTenantPositiveControl() {
        // Non-Bosta couriers G4a: Settings → Returns portal's "accept returns for other couriers" reads the caller's
        // tenant row only — another tenant's switches never show through.
        UUID otherTenant = UUID.randomUUID();
        jdbc.update("UPDATE tenants SET generic_courier_enabled = true, portal_generic_returns_enabled = false WHERE id = ?", tenantId);
        jdbc.update("INSERT INTO tenants (id, name, generic_courier_enabled, portal_generic_returns_enabled, portal_generic_returns_since) " +
                    "VALUES (?, 'Cov G4a Other', false, true, now())", otherTenant);
        try {
            ResponseEntity<Map> r = get("/api/v1/tenant/portal-settings/other-couriers", Map.class);
            assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(r.getBody()).as("same-tenant positive control: this tenant ships with other couriers, switch off")
                .containsEntry("available", true).containsEntry("enabled", false).containsEntry("since", null);
        } finally {
            jdbc.update("UPDATE tenants SET generic_courier_enabled = false WHERE id = ?", tenantId);
            jdbc.update("DELETE FROM tenants WHERE id = ?", otherTenant);
        }
    }

    @Test
    void customerFees_crossTenantIsolated_withSameTenantPositiveControl() {
        // Returns portal fees F1: Customer fees reads the caller's rules, overrides and tenant settings only.
        UUID otherTenant = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name, portal_exchange_any_product, portal_merchant_fault_reasons) " +
                    "VALUES (?, 'Cov F1 Other', true, ARRAY['other']::text[])", otherTenant);
        jdbc.update("INSERT INTO portal_fee_rules (tenant_id, kind, enabled, mode, amount) VALUES (?, 'refund', true, 'fixed', 99)", otherTenant);
        jdbc.update("INSERT INTO portal_fee_area_overrides (tenant_id, kind, city_id, mode, amount) VALUES (?, 'refund', 'CVF1-OTHER', 'fixed', 5)", otherTenant);
        jdbc.update("INSERT INTO portal_fee_rules (tenant_id, kind, enabled, mode, percent) VALUES (?, 'exchange', false, 'percent', 10)", tenantId);
        try {
            ResponseEntity<Map> r = get("/api/v1/tenant/portal-settings/customer-fees", Map.class);
            assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
            Map<String, Object> rules = (Map<String, Object>) r.getBody().get("rules");
            assertThat(rules.get("refund")).as("the other tenant's refund rule never shows through").isNull();
            assertThat((Map<String, Object>) rules.get("exchange")).as("same-tenant positive control: own exchange rule")
                .containsEntry("mode", "percent").containsEntry("enabled", false);
            assertThat((List<?>) r.getBody().get("overrides")).as("no override of the other tenant").isEmpty();
            assertThat((List<Object>) r.getBody().get("merchantFaultReasons")).as("own default reasons")
                .containsExactly("damaged", "not_as_pictured", "wrong_item");
            assertThat((Map<String, Object>) r.getBody().get("exchangePricing")).containsEntry("anyProduct", false);
        } finally {
            jdbc.update("DELETE FROM portal_fee_rules WHERE tenant_id IN (?, ?)", tenantId, otherTenant);
            jdbc.update("DELETE FROM portal_fee_area_overrides WHERE tenant_id = ?", otherTenant);
            jdbc.update("DELETE FROM tenants WHERE id = ?", otherTenant);
        }
    }

    @Test
    void genericCarriers_crossTenantIsolated_withSameTenantPositiveControl() {
        // Non-Bosta couriers G3: the Orders filter's carriers (generic legs with the courier) are the caller's only.
        UUID mine = UUID.randomUUID();
        jdbc.update("INSERT INTO orders (id, tenant_id, store_id, external_id, number, status, placed_at, on_hold) " +
                    "VALUES (?, ?, ?, 'EXT-CVG-G3-A', '#CVG-G3-A', 'packed'::order_status, now(), false)",
                    mine, tenantId, storeId);
        jdbc.update("INSERT INTO shipments (tenant_id, order_id, provider, tracking_number, tracking_key, internal_state, " +
                    "carrier_name) VALUES (?, ?, 'generic', 'CVG-G3-A1', 'CVGG3A1', 'with_courier', 'Cov-A Couriers')", tenantId, mine);

        UUID otherTenant = UUID.randomUUID(), otherStore = UUID.randomUUID(), otherOrder = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name, generic_courier_enabled) VALUES (?, 'Cov G3 Other', true)", otherTenant);
        jdbc.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status) " +
                    "VALUES (?, ?, 'shopify', 'cov-g3-other.myshopify.com', 'disconnected')", otherStore, otherTenant);
        jdbc.update("INSERT INTO orders (id, tenant_id, store_id, external_id, number, status, placed_at, on_hold) " +
                    "VALUES (?, ?, ?, 'EXT-CVG-G3-B', '#CVG-G3-B', 'packed'::order_status, now(), false)",
                    otherOrder, otherTenant, otherStore);
        jdbc.update("INSERT INTO shipments (tenant_id, order_id, provider, tracking_number, tracking_key, internal_state, " +
                    "carrier_name) VALUES (?, ?, 'generic', 'CVG-G3-B1', 'CVGG3B1', 'with_courier', 'Cov-B Couriers')", otherTenant, otherOrder);
        try {
            ResponseEntity<String> carriers = get("/api/v1/generic-shipments/carriers", String.class);
            assertThat(carriers.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(carriers.getBody()).as("same-tenant positive control")
                .contains("{\"carrier\":\"Cov-A Couriers\",\"withCourier\":1}");
            assertThat(carriers.getBody()).as("other tenant's carriers never visible").doesNotContain("Cov-B Couriers");
        } finally {
            jdbc.update("DELETE FROM shipments WHERE order_id IN (?, ?)", mine, otherOrder);
            jdbc.update("DELETE FROM orders  WHERE id IN (?, ?)", mine, otherOrder);
            jdbc.update("DELETE FROM stores  WHERE tenant_id = ?", otherTenant);
            jdbc.update("DELETE FROM tenants WHERE id = ?", otherTenant);
        }
    }

    @Test
    void labelCodeBatchPdf_crossTenantIsolated_withSameTenantPositiveControl() {
        // Flexible labeling slice 1 (named since slice 3): a label-code batch PDF is the caller's own batch only.
        UUID otherTenant = UUID.randomUUID(), otherUser = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name, flexible_labeling_enabled) VALUES (?, 'Cov LC Other', true)", otherTenant);
        jdbc.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role) " +
                    "VALUES (?, ?, 'Cov LC Other', 'cov-lc-other@test.com', 'hash', 'owner')", otherUser, otherTenant);
        jdbc.update("UPDATE tenants SET flexible_labeling_enabled = true WHERE id = ?", tenantId);
        // Fixture rows in the V181 shape (named codes: variant_id required; no blank-label size columns). The other
        // tenant's code borrows this tenant's variant id only to satisfy the FK — its batch is refused before any read.
        UUID mine = jdbc.queryForObject(
            "INSERT INTO label_code_batches (tenant_id, kind, count, idempotency_key, created_by) " +
            "VALUES (?, 'pack', 1, 'cov-lc-a', ?) RETURNING id", UUID.class, tenantId, ownerUserId);
        jdbc.update("INSERT INTO label_codes (tenant_id, code, kind, batch_id, issued_by, variant_id) VALUES (?, 'P990001', 'pack', ?, ?, ?)",
                    tenantId, mine, ownerUserId, variantId);
        UUID theirs = jdbc.queryForObject(
            "INSERT INTO label_code_batches (tenant_id, kind, count, idempotency_key, created_by) " +
            "VALUES (?, 'pack', 1, 'cov-lc-b', ?) RETURNING id", UUID.class, otherTenant, otherUser);
        jdbc.update("INSERT INTO label_codes (tenant_id, code, kind, batch_id, issued_by, variant_id) VALUES (?, 'P990002', 'pack', ?, ?, ?)",
                    otherTenant, theirs, otherUser, variantId);
        try {
            ResponseEntity<byte[]> own = get("/api/v1/label-codes/batches/" + mine + "/pdf", byte[].class);
            assertThat(own.getStatusCode()).as("same-tenant positive control").isEqualTo(HttpStatus.OK);
            assertThat(own.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PDF);
            ResponseEntity<String> other = get("/api/v1/label-codes/batches/" + theirs + "/pdf", String.class);
            assertThat(other.getStatusCode()).as("another tenant's batch is never served").isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(other.getBody()).contains("BATCH_NOT_FOUND").doesNotContain("P990002");
        } finally {
            jdbc.update("DELETE FROM label_codes        WHERE tenant_id IN (?, ?)", tenantId, otherTenant);
            jdbc.update("DELETE FROM label_code_batches WHERE tenant_id IN (?, ?)", tenantId, otherTenant);
            jdbc.update("UPDATE tenants SET flexible_labeling_enabled = false WHERE id = ?", tenantId);
            jdbc.update("DELETE FROM users   WHERE id = ?", otherUser);
            jdbc.update("DELETE FROM tenants WHERE id = ?", otherTenant);
        }
    }

    @Test
    void tagStock_crossTenantIsolated_withSameTenantPositiveControl() {
        // Flexible labeling slice 3: Tag stock lists the caller's untagged stock only; another tenant's session is 404.
        UUID otherTenant = UUID.randomUUID(), otherUser = UUID.randomUUID(), otherLoc = UUID.randomUUID(), otherSession = UUID.randomUUID();
        UUID otherStore = UUID.randomUUID(), otherProduct = UUID.randomUUID(), otherVariant = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name, flexible_labeling_enabled) VALUES (?, 'Cov TS Other', true)", otherTenant);
        jdbc.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role) " +
                    "VALUES (?, ?, 'Cov TS', 'cov-ts-other@test.com', 'hash', 'owner')", otherUser, otherTenant);
        jdbc.update("INSERT INTO locations (id, tenant_id, name, type, is_default, is_fulfillment) " +
                    "VALUES (?, ?, 'Cov TS Main', 'warehouse', true, true)", otherLoc, otherTenant);
        jdbc.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status) " +
                    "VALUES (?, ?, 'shopify', 'cov-ts-other.myshopify.com', 'disconnected')", otherStore, otherTenant);
        jdbc.update("INSERT INTO products (id, tenant_id, store_id, external_id, title, status) " +
                    "VALUES (?, ?, ?, 'P-CVG-TS-B', 'Other Tenant Hoodie', 'active')", otherProduct, otherTenant, otherStore);
        jdbc.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku) " +
                    "VALUES (?, ?, ?, 'V-CVG-TS-B', 'Default Title', 'CVG-TS-OTHER')", otherVariant, otherTenant, otherProduct);
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_location_id) " +
                    "VALUES ('01CVGTSOTHERPIECE000000001', ?, ?, 'PC-01CVGTSOTHERPIECE000000001', NULL, 'available', ?)",
                    otherTenant, otherVariant, otherLoc);
        jdbc.update("INSERT INTO tag_sessions (id, tenant_id, location_id, started_by) VALUES (?, ?, ?, ?)",
                    otherSession, otherTenant, otherLoc, otherUser);
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_location_id) " +
                    "VALUES ('01CVGTSMINEPIECE0000000001', ?, ?, 'PC-01CVGTSMINEPIECE0000000001', NULL, 'available', ?)",
                    tenantId, variantId, locationId);
        jdbc.update("UPDATE tenants SET flexible_labeling_enabled = true WHERE id = ?", tenantId);
        UUID mySession = UUID.randomUUID();
        jdbc.update("INSERT INTO tag_sessions (id, tenant_id, location_id, started_by) VALUES (?, ?, ?, ?)",
                    mySession, tenantId, locationId, ownerUserId);
        try {
            ResponseEntity<String> list = get("/api/v1/tag-stock", String.class);
            assertThat(list.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(list.getBody()).as("same-tenant positive control").contains("Coverage Widget");
            assertThat(list.getBody()).as("another tenant's stock never listed").doesNotContain("Other Tenant Hoodie");
            assertThat(get("/api/v1/tag-stock/sessions/" + mySession, String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(get("/api/v1/tag-stock/sessions/" + otherSession, String.class).getStatusCode())
                .as("another tenant's session").isEqualTo(HttpStatus.NOT_FOUND);
        } finally {
            jdbc.update("DELETE FROM tag_sessions WHERE id IN (?, ?)", mySession, otherSession);
            jdbc.update("DELETE FROM pieces WHERE id IN ('01CVGTSOTHERPIECE000000001', '01CVGTSMINEPIECE0000000001')");
            jdbc.update("UPDATE tenants SET flexible_labeling_enabled = false WHERE id = ?", tenantId);
            jdbc.update("DELETE FROM variants WHERE id = ?", otherVariant);
            jdbc.update("DELETE FROM products WHERE id = ?", otherProduct);
            jdbc.update("DELETE FROM stores WHERE id = ?", otherStore);
            jdbc.update("DELETE FROM locations WHERE id = ?", otherLoc);
            jdbc.update("DELETE FROM users WHERE id = ?", otherUser);
            jdbc.update("DELETE FROM tenants WHERE id = ?", otherTenant);
        }
    }

    @Test
    void stockTakeUntaggedCounts_crossTenantIsolated_withSameTenantPositiveControl() {
        // Flexible labeling slice 7: a session's untagged counts list the caller's own rows; another tenant's
        // session is 404 — its variant never appears.
        UUID otherTenant = UUID.randomUUID(), otherUser = UUID.randomUUID(), otherLoc = UUID.randomUUID(), otherSession = UUID.randomUUID();
        UUID otherStore = UUID.randomUUID(), otherProduct = UUID.randomUUID(), otherVariant = UUID.randomUUID();
        UUID mySession = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name, flexible_labeling_enabled) VALUES (?, 'Cov SU Other', true)", otherTenant);
        jdbc.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role) " +
                    "VALUES (?, ?, 'Cov SU', 'cov-su-other@test.com', 'hash', 'owner')", otherUser, otherTenant);
        jdbc.update("INSERT INTO locations (id, tenant_id, name, type, is_default, is_fulfillment) " +
                    "VALUES (?, ?, 'Cov SU Main', 'warehouse', true, true)", otherLoc, otherTenant);
        jdbc.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status) " +
                    "VALUES (?, ?, 'shopify', 'cov-su-other.myshopify.com', 'disconnected')", otherStore, otherTenant);
        jdbc.update("INSERT INTO products (id, tenant_id, store_id, external_id, title, status) " +
                    "VALUES (?, ?, ?, 'P-CVG-SU-B', 'Other Tenant Scarf', 'active')", otherProduct, otherTenant, otherStore);
        jdbc.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku) " +
                    "VALUES (?, ?, ?, 'V-CVG-SU-B', 'Default Title', 'CVG-SU-OTHER')", otherVariant, otherTenant, otherProduct);
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_location_id) " +
                    "VALUES ('01CVGSUOTHERPIECE000000001', ?, ?, 'PC-01CVGSUOTHERPIECE000000001', NULL, 'available', ?)",
                    otherTenant, otherVariant, otherLoc);
        jdbc.update("INSERT INTO stock_take_sessions (id, tenant_id, status, scope_type, location_id, opened_by) " +
                    "VALUES (?, ?, 'open', 'all', ?, ?)", otherSession, otherTenant, otherLoc, otherUser);
        jdbc.update("INSERT INTO stock_take_expected (tenant_id, session_id, piece_id, variant_id, status_at_open, untagged_at_open) " +
                    "VALUES (?, ?, '01CVGSUOTHERPIECE000000001', ?, 'available', true)", otherTenant, otherSession, otherVariant);
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_location_id) " +
                    "VALUES ('01CVGSUMINEPIECE0000000001', ?, ?, 'PC-01CVGSUMINEPIECE0000000001', NULL, 'available', ?)",
                    tenantId, variantId, locationId);
        jdbc.update("UPDATE tenants SET flexible_labeling_enabled = true WHERE id = ?", tenantId);
        jdbc.update("INSERT INTO stock_take_sessions (id, tenant_id, status, scope_type, location_id, opened_by) " +
                    "VALUES (?, ?, 'open', 'all', ?, ?)", mySession, tenantId, locationId, ownerUserId);
        jdbc.update("INSERT INTO stock_take_expected (tenant_id, session_id, piece_id, variant_id, status_at_open, untagged_at_open) " +
                    "VALUES (?, ?, '01CVGSUMINEPIECE0000000001', ?, 'available', true)", tenantId, mySession, variantId);
        try {
            ResponseEntity<String> mine = get("/api/v1/stock-takes/sessions/" + mySession + "/untagged-counts", String.class);
            assertThat(mine.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(mine.getBody()).as("same-tenant positive control").contains(variantId.toString()).contains("\"counted\":null");
            assertThat(mine.getBody()).as("the counting screen is blind").doesNotContain("expected");
            assertThat(mine.getBody()).as("another tenant's variant never listed").doesNotContain(otherVariant.toString());
            assertThat(get("/api/v1/stock-takes/sessions/" + otherSession + "/untagged-counts", String.class).getStatusCode())
                .as("another tenant's session").isEqualTo(HttpStatus.NOT_FOUND);
        } finally {
            jdbc.update("DELETE FROM stock_take_expected WHERE session_id IN (?, ?)", mySession, otherSession);
            jdbc.update("DELETE FROM stock_take_sessions WHERE id IN (?, ?)", mySession, otherSession);
            jdbc.update("DELETE FROM pieces WHERE id IN ('01CVGSUOTHERPIECE000000001', '01CVGSUMINEPIECE0000000001')");
            jdbc.update("UPDATE tenants SET flexible_labeling_enabled = false WHERE id = ?", tenantId);
            jdbc.update("DELETE FROM variants WHERE id = ?", otherVariant);
            jdbc.update("DELETE FROM products WHERE id = ?", otherProduct);
            jdbc.update("DELETE FROM stores WHERE id = ?", otherStore);
            jdbc.update("DELETE FROM locations WHERE id = ?", otherLoc);
            jdbc.update("DELETE FROM users WHERE id = ?", otherUser);
            jdbc.update("DELETE FROM tenants WHERE id = ?", otherTenant);
        }
    }

    /** A send-out-and-back transfer from {@code from} that is SENT (on its way back), one piece of {@code variant} on it. */
    private void sentRoundTrip(UUID tenant, UUID user, UUID from, UUID destination, UUID variant, UUID transfer, String pieceId, String code) {
        jdbc.update("INSERT INTO transfers (id, tenant_id, transfer_type, destination_location_id, status, created_by) " +
                    "VALUES (?, ?, 'other', ?, 'sent', ?)", transfer, tenant, destination, user);
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_location_id) " +
                    "VALUES (?, ?, ?, ?, ?, 'out_on_transfer', ?)", pieceId, tenant, variant, "PC-" + pieceId, code, destination);
        UUID line = UUID.randomUUID();
        jdbc.update("INSERT INTO transfer_lines (id, tenant_id, transfer_id, variant_id, qty_out) VALUES (?, ?, ?, ?, 1)",
                    line, tenant, transfer, variant);
        jdbc.update("INSERT INTO transfer_pieces (id, tenant_id, transfer_id, line_id, piece_id, from_location_id) " +
                    "VALUES (?, ?, ?, ?, ?, ?)", UUID.randomUUID(), tenant, transfer, line, pieceId, from);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> openTransfersQuery(JdbcTemplate j, UUID tenant, UUID location) throws Exception {
        var m = Class.forName("com.traceability.inventory.StockTakeOutOfScope").getDeclaredMethod("openTransfers",
            JdbcTemplate.class, UUID.class, UUID.class, List.class);
        m.setAccessible(true);
        return (List<Map<String, Object>>) m.invoke(null, j, tenant, location, null);
    }

    @Test
    void stockTakeOpenTransfers_crossTenantIsolated_withSameTenantPositiveControl() throws Exception {
        // 123ru7v3w65: the open-time warning lists only the caller's own open transfers. Over HTTP (tenant A), then the
        // query itself as app_user under RLS (A sees A's, B sees B's, A can never see B's), and on the BYPASSRLS pool
        // the query's own tenant filter still refuses B's location for tenant A.
        UUID otherTenant = UUID.randomUUID(), otherUser = UUID.randomUUID(), otherLoc = UUID.randomUUID(), otherAway = UUID.randomUUID();
        UUID otherStore = UUID.randomUUID(), otherProduct = UUID.randomUUID(), otherVariant = UUID.randomUUID();
        UUID myAway = UUID.randomUUID(), myTransfer = UUID.randomUUID(), otherTransfer = UUID.randomUUID();
        String myPiece = "01CVGOTMINEPIECE0000000001", otherPiece = "01CVGOTOTHERPIECE000000001";
        jdbc.update("INSERT INTO tenants (id, name) VALUES (?, 'Cov OT Other')", otherTenant);
        jdbc.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role) " +
                    "VALUES (?, ?, 'Cov OT', 'cov-ot-other@test.com', 'hash', 'owner')", otherUser, otherTenant);
        jdbc.update("INSERT INTO locations (id, tenant_id, name, type, is_default, is_fulfillment) " +
                    "VALUES (?, ?, 'Cov OT Main', 'warehouse', true, true)", otherLoc, otherTenant);
        jdbc.update("INSERT INTO locations (id, tenant_id, name, type, is_default, is_fulfillment) " +
                    "VALUES (?, ?, 'Cov OT Other Showroom', 'showroom', false, false)", otherAway, otherTenant);
        jdbc.update("INSERT INTO locations (id, tenant_id, name, type, is_default, is_fulfillment) " +
                    "VALUES (?, ?, 'Cov OT Lokaminia', 'showroom', false, false)", myAway, tenantId);
        jdbc.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status) " +
                    "VALUES (?, ?, 'shopify', 'cov-ot-other.myshopify.com', 'disconnected')", otherStore, otherTenant);
        jdbc.update("INSERT INTO products (id, tenant_id, store_id, external_id, title, status) " +
                    "VALUES (?, ?, ?, 'P-CVG-OT-B', 'Other Tenant Jacket', 'active')", otherProduct, otherTenant, otherStore);
        jdbc.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku) " +
                    "VALUES (?, ?, ?, 'V-CVG-OT-B', 'M', 'CVG-OT-OTHER')", otherVariant, otherTenant, otherProduct);
        sentRoundTrip(tenantId, ownerUserId, locationId, myAway, variantId, myTransfer, myPiece, "P932001");
        sentRoundTrip(otherTenant, otherUser, otherLoc, otherAway, otherVariant, otherTransfer, otherPiece, "P932001");
        try {
            ResponseEntity<Map> resp = get("/api/v1/stock-takes/open-transfers", Map.class);
            assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> rows = (List<Map<String, Object>>) resp.getBody().get("openTransfers");
            assertThat(rows).extracting(r -> r.get("id")).as("same-tenant positive control; never B's transfer")
                .containsExactly(myTransfer.toString());
            assertThat(rows.get(0)).containsEntry("direction", "inbound").containsEntry("pieceCount", 1)
                .containsEntry("from", "Cov OT Lokaminia");
            assertThat(get("/api/v1/stock-takes/open-transfers?locationId=" + otherLoc, Map.class).getStatusCode())
                .as("another tenant's location is refused").isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);

            assertThat(openTransfersQuery(jdbc, tenantId, otherLoc))
                .as("BYPASSRLS pool: the query's tenant filter refuses B's location for tenant A").isEmpty();

            var appDs = new com.traceability.tenancy.TenantAwareDataSource(
                new org.springframework.jdbc.datasource.DriverManagerDataSource(POSTGRES.getJdbcUrl(), "app_user", "testpw"));
            var appJdbc = new JdbcTemplate(appDs);
            var tx = new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(appDs));
            com.traceability.tenancy.TenantContext.set(tenantId);
            try {
                assertThat((List<Map<String, Object>>) tx.execute(st -> uncheckedOpenTransfers(appJdbc, tenantId, locationId))).extracting(r -> r.get("id"))
                    .as("same-tenant positive control (app_user)").containsExactly(myTransfer);
                assertThat((List<Map<String, Object>>) tx.execute(st -> uncheckedOpenTransfers(appJdbc, otherTenant, otherLoc)))
                    .as("another tenant's transfer is invisible to app_user").isEmpty();
            } finally {
                com.traceability.tenancy.TenantContext.clear();
            }
            com.traceability.tenancy.TenantContext.set(otherTenant);
            try {
                assertThat((List<Map<String, Object>>) tx.execute(st -> uncheckedOpenTransfers(appJdbc, otherTenant, otherLoc))).extracting(r -> r.get("id"))
                    .as("tenant B sees only B's (app_user)").containsExactly(otherTransfer);
                assertThat((List<Map<String, Object>>) tx.execute(st -> uncheckedOpenTransfers(appJdbc, tenantId, locationId)))
                    .as("tenant B never sees A's (app_user)").isEmpty();
            } finally {
                com.traceability.tenancy.TenantContext.clear();
            }
        } finally {
            jdbc.update("DELETE FROM transfer_pieces WHERE transfer_id IN (?, ?)", myTransfer, otherTransfer);
            jdbc.update("DELETE FROM transfer_lines WHERE transfer_id IN (?, ?)", myTransfer, otherTransfer);
            jdbc.update("DELETE FROM transfers WHERE id IN (?, ?)", myTransfer, otherTransfer);
            jdbc.update("DELETE FROM pieces WHERE id IN (?, ?)", myPiece, otherPiece);
            jdbc.update("DELETE FROM variants WHERE id = ?", otherVariant);
            jdbc.update("DELETE FROM products WHERE id = ?", otherProduct);
            jdbc.update("DELETE FROM stores WHERE id = ?", otherStore);
            jdbc.update("DELETE FROM locations WHERE id IN (?, ?, ?)", otherLoc, otherAway, myAway);
            jdbc.update("DELETE FROM users WHERE id = ?", otherUser);
            jdbc.update("DELETE FROM tenants WHERE id = ?", otherTenant);
        }
    }

    private static List<Map<String, Object>> uncheckedOpenTransfers(JdbcTemplate j, UUID tenant, UUID location) {
        try { return openTransfersQuery(j, tenant, location); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }

    @Test
    void labelRuns_crossTenantIsolated_withSameTenantPositiveControl() {
        // Flexible labeling slice 6a: the runs list, a run and its label PDF are the caller's own only.
        UUID otherTenant = UUID.randomUUID(), otherUser = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name, flexible_labeling_enabled) VALUES (?, 'Cov LR Other', true)", otherTenant);
        jdbc.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role) " +
                    "VALUES (?, ?, 'Cov LR Other', 'cov-lr-other@test.com', 'hash', 'owner')", otherUser, otherTenant);
        jdbc.update("UPDATE tenants SET flexible_labeling_enabled = true WHERE id = ?", tenantId);
        // The other tenant's line borrows this tenant's variant id only to satisfy the FK — its run is refused before any read.
        UUID mine = jdbc.queryForObject("INSERT INTO label_runs (tenant_id, factory_name, created_by) " +
            "VALUES (?, 'Cov Mine Factory', ?) RETURNING id", UUID.class, tenantId, ownerUserId);
        UUID myLine = jdbc.queryForObject("INSERT INTO label_run_lines (tenant_id, run_id, line_no, variant_id, expected_qty) " +
            "VALUES (?, ?, 1, ?, 1) RETURNING id", UUID.class, tenantId, mine, variantId);
        UUID myBatch = jdbc.queryForObject("INSERT INTO label_code_batches (tenant_id, kind, count, idempotency_key, created_by, run_id) " +
            "VALUES (?, 'factory', 1, 'cov-lr-a', ?, ?) RETURNING id", UUID.class, tenantId, ownerUserId, mine);
        jdbc.update("INSERT INTO label_codes (tenant_id, code, kind, batch_id, issued_by, variant_id, run_line_id) " +
            "VALUES (?, 'P990101', 'factory', ?, ?, ?, ?)", tenantId, myBatch, ownerUserId, variantId, myLine);
        UUID theirs = jdbc.queryForObject("INSERT INTO label_runs (tenant_id, factory_name, created_by) " +
            "VALUES (?, 'Cov Their Factory', ?) RETURNING id", UUID.class, otherTenant, otherUser);
        UUID theirLine = jdbc.queryForObject("INSERT INTO label_run_lines (tenant_id, run_id, line_no, variant_id, expected_qty) " +
            "VALUES (?, ?, 1, ?, 1) RETURNING id", UUID.class, otherTenant, theirs, variantId);
        UUID theirBatch = jdbc.queryForObject("INSERT INTO label_code_batches (tenant_id, kind, count, idempotency_key, created_by, run_id) " +
            "VALUES (?, 'factory', 1, 'cov-lr-b', ?, ?) RETURNING id", UUID.class, otherTenant, otherUser, theirs);
        jdbc.update("INSERT INTO label_codes (tenant_id, code, kind, batch_id, issued_by, variant_id, run_line_id) " +
            "VALUES (?, 'P990102', 'factory', ?, ?, ?, ?)", otherTenant, theirBatch, otherUser, variantId, theirLine);
        try {
            ResponseEntity<String> list = get("/api/v1/label-runs", String.class);
            assertThat(list.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(list.getBody()).as("same-tenant positive control").contains("Cov Mine Factory");
            assertThat(list.getBody()).as("another tenant's run never listed").doesNotContain("Cov Their Factory");
            assertThat(get("/api/v1/label-runs/" + mine, String.class).getBody()).contains("Cov Mine Factory");
            ResponseEntity<byte[]> pdf = get("/api/v1/label-runs/" + mine + "/pdf?part=1", byte[].class);
            assertThat(pdf.getStatusCode()).as("same-tenant positive control").isEqualTo(HttpStatus.OK);
            assertThat(pdf.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PDF);
            ResponseEntity<String> other = get("/api/v1/label-runs/" + theirs, String.class);
            assertThat(other.getStatusCode()).as("another tenant's run").isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(other.getBody()).doesNotContain("Cov Their Factory");
            ResponseEntity<String> otherPdf = get("/api/v1/label-runs/" + theirs + "/pdf?part=1", String.class);
            assertThat(otherPdf.getStatusCode()).as("another tenant's labels").isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(otherPdf.getBody()).doesNotContain("P990102");
        } finally {
            jdbc.update("DELETE FROM label_codes        WHERE tenant_id IN (?, ?)", tenantId, otherTenant);
            jdbc.update("DELETE FROM label_code_batches WHERE tenant_id IN (?, ?)", tenantId, otherTenant);
            jdbc.update("DELETE FROM label_run_lines    WHERE tenant_id IN (?, ?)", tenantId, otherTenant);
            jdbc.update("DELETE FROM label_runs         WHERE tenant_id IN (?, ?)", tenantId, otherTenant);
            jdbc.update("UPDATE tenants SET flexible_labeling_enabled = false WHERE id = ?", tenantId);
            jdbc.update("DELETE FROM users   WHERE id = ?", otherUser);
            jdbc.update("DELETE FROM tenants WHERE id = ?", otherTenant);
        }
    }

    @Test
    void factoryReceiving_crossTenantIsolated_withSameTenantPositiveControl() {
        // Flexible labeling slice 6b: a factory session's progress and its "piece without a label" PDF are the caller's own.
        UUID otherTenant = UUID.randomUUID(), otherUser = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name, flexible_labeling_enabled) VALUES (?, 'Cov FR Other', true)", otherTenant);
        jdbc.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role) " +
                    "VALUES (?, ?, 'Cov FR Other', 'cov-fr-other@test.com', 'hash', 'owner')", otherUser, otherTenant);
        jdbc.update("UPDATE tenants SET flexible_labeling_enabled = true WHERE id = ?", tenantId);
        UUID[] mine = factorySession(tenantId, ownerUserId, "Cov FR Mine Factory", "P990201", "cov-fr-a");
        UUID[] theirs = factorySession(otherTenant, otherUser, "Cov FR Their Factory", "P990202", "cov-fr-b");
        try {
            ResponseEntity<String> session = get("/api/v1/receiving/sessions/" + mine[0], String.class);
            assertThat(session.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(session.getBody()).as("same-tenant positive control").contains("Cov FR Mine Factory");
            ResponseEntity<byte[]> pdf = get("/api/v1/receiving/sessions/" + mine[0] + "/factory/labels/" + mine[1] + "/pdf", byte[].class);
            assertThat(pdf.getStatusCode()).as("same-tenant positive control").isEqualTo(HttpStatus.OK);
            assertThat(pdf.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PDF);
            ResponseEntity<String> other = get("/api/v1/receiving/sessions/" + theirs[0], String.class);
            assertThat(other.getStatusCode()).as("another tenant's session").isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(String.valueOf(other.getBody())).doesNotContain("Cov FR Their Factory");
            ResponseEntity<String> otherPdf = get("/api/v1/receiving/sessions/" + theirs[0] + "/factory/labels/" + theirs[1] + "/pdf", String.class);
            assertThat(otherPdf.getStatusCode()).as("another tenant's label").isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(String.valueOf(otherPdf.getBody())).doesNotContain("P990202");
            ResponseEntity<String> mixed = get("/api/v1/receiving/sessions/" + mine[0] + "/factory/labels/" + theirs[1] + "/pdf", String.class);
            assertThat(mixed.getStatusCode()).as("another tenant's label through my session").isEqualTo(HttpStatus.NOT_FOUND);
        } finally {
            jdbc.update("DELETE FROM receipts           WHERE tenant_id IN (?, ?)", tenantId, otherTenant);
            jdbc.update("DELETE FROM label_codes        WHERE tenant_id IN (?, ?)", tenantId, otherTenant);
            jdbc.update("DELETE FROM label_code_batches WHERE tenant_id IN (?, ?)", tenantId, otherTenant);
            jdbc.update("DELETE FROM label_run_lines    WHERE tenant_id IN (?, ?)", tenantId, otherTenant);
            jdbc.update("DELETE FROM label_runs         WHERE tenant_id IN (?, ?)", tenantId, otherTenant);
            jdbc.update("UPDATE tenants SET flexible_labeling_enabled = false WHERE id = ?", tenantId);
            jdbc.update("DELETE FROM users   WHERE id = ?", otherUser);
            jdbc.update("DELETE FROM tenants WHERE id = ?", otherTenant);
        }
    }

    @Test
    void labelRunReport_crossTenantIsolated_withSameTenantPositiveControl() {
        // Flexible labeling slice 6c: a run's shortfall report (CSV + PDF) is the caller's own run only.
        UUID otherTenant = UUID.randomUUID(), otherUser = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name, flexible_labeling_enabled) VALUES (?, 'Cov RR Other', true)", otherTenant);
        jdbc.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role) " +
                    "VALUES (?, ?, 'Cov RR Other', 'cov-rr-other@test.com', 'hash', 'owner')", otherUser, otherTenant);
        jdbc.update("UPDATE tenants SET flexible_labeling_enabled = true WHERE id = ?", tenantId);
        UUID[] mine = factorySession(tenantId, ownerUserId, "Cov RR Mine Factory", "P990301", "cov-rr-a");
        UUID[] theirs = factorySession(otherTenant, otherUser, "Cov RR Their Factory", "P990302", "cov-rr-b");
        UUID myRun = jdbc.queryForObject("SELECT label_run_id FROM receipts WHERE id = ?", UUID.class, mine[0]);
        UUID theirRun = jdbc.queryForObject("SELECT label_run_id FROM receipts WHERE id = ?", UUID.class, theirs[0]);
        try {
            ResponseEntity<String> csv = get("/api/v1/label-runs/" + myRun + "/report/csv", String.class);
            assertThat(csv.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(csv.getBody()).as("same-tenant positive control").contains("Cov RR Mine Factory");
            ResponseEntity<byte[]> pdf = get("/api/v1/label-runs/" + myRun + "/report/pdf", byte[].class);
            assertThat(pdf.getStatusCode()).as("same-tenant positive control").isEqualTo(HttpStatus.OK);
            assertThat(pdf.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PDF);
            ResponseEntity<String> otherCsv = get("/api/v1/label-runs/" + theirRun + "/report/csv", String.class);
            assertThat(otherCsv.getStatusCode()).as("another tenant's run").isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(String.valueOf(otherCsv.getBody())).doesNotContain("Cov RR Their Factory");
            ResponseEntity<String> otherPdf = get("/api/v1/label-runs/" + theirRun + "/report/pdf", String.class);
            assertThat(otherPdf.getStatusCode()).as("another tenant's run").isEqualTo(HttpStatus.NOT_FOUND);
        } finally {
            jdbc.update("DELETE FROM receipts           WHERE tenant_id IN (?, ?)", tenantId, otherTenant);
            jdbc.update("DELETE FROM label_codes        WHERE tenant_id IN (?, ?)", tenantId, otherTenant);
            jdbc.update("DELETE FROM label_code_batches WHERE tenant_id IN (?, ?)", tenantId, otherTenant);
            jdbc.update("DELETE FROM label_run_lines    WHERE tenant_id IN (?, ?)", tenantId, otherTenant);
            jdbc.update("DELETE FROM label_runs         WHERE tenant_id IN (?, ?)", tenantId, otherTenant);
            jdbc.update("UPDATE tenants SET flexible_labeling_enabled = false WHERE id = ?", tenantId);
            jdbc.update("DELETE FROM users   WHERE id = ?", otherUser);
            jdbc.update("DELETE FROM tenants WHERE id = ?", otherTenant);
        }
    }

    /** An open factory receiving session of a one-line run with one issued factory code: {session id, code id}. */
    private UUID[] factorySession(UUID tenant, UUID user, String factory, String code, String key) {
        // The other tenant's line borrows this tenant's variant id only to satisfy the FK — its rows are never read.
        UUID run = jdbc.queryForObject("INSERT INTO label_runs (tenant_id, factory_name, created_by) VALUES (?, ?, ?) RETURNING id",
            UUID.class, tenant, factory, user);
        UUID line = jdbc.queryForObject("INSERT INTO label_run_lines (tenant_id, run_id, line_no, variant_id, expected_qty) " +
            "VALUES (?, ?, 1, ?, 1) RETURNING id", UUID.class, tenant, run, variantId);
        UUID batch = jdbc.queryForObject("INSERT INTO label_code_batches (tenant_id, kind, count, idempotency_key, created_by, run_id) " +
            "VALUES (?, 'factory', 1, ?, ?, ?) RETURNING id", UUID.class, tenant, key, user, run);
        UUID codeId = jdbc.queryForObject("INSERT INTO label_codes (tenant_id, code, kind, batch_id, issued_by, variant_id, run_line_id) " +
            "VALUES (?, ?, 'factory', ?, ?, ?, ?) RETURNING id", UUID.class, tenant, code, batch, user, variantId, line);
        UUID session = jdbc.queryForObject("INSERT INTO receipts (tenant_id, reference, status, mode, label_run_id) " +
            "VALUES (?, 'COV-FR', 'open', 'factory', ?) RETURNING id", UUID.class, tenant, run);
        return new UUID[] { session, codeId };
    }

    @Test
    void labelSettings_crossTenantIsolated_withSameTenantPositiveControl() {
        // Flexible labeling slice 8: the receiving default mode is read from the caller's own tenants row only.
        UUID otherTenant = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name, flexible_labeling_enabled, receiving_default_mode) " +
                    "VALUES (?, 'Cov LS Other', true, 'print_stick')", otherTenant);
        jdbc.update("UPDATE tenants SET flexible_labeling_enabled = true, receiving_default_mode = 'count_only' WHERE id = ?", tenantId);
        try {
            ResponseEntity<String> mine = get("/api/v1/label-settings", String.class);
            assertThat(mine.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(mine.getBody()).as("same-tenant positive control").contains("\"receivingDefaultMode\":\"count_only\"");
            assertThat(mine.getBody()).as("never another tenant's row").doesNotContain("print_stick");
        } finally {
            jdbc.update("UPDATE tenants SET flexible_labeling_enabled = false, receiving_default_mode = 'print_stick' WHERE id = ?", tenantId);
            jdbc.update("DELETE FROM tenants WHERE id = ?", otherTenant);
        }
    }

    @Test
    void places_crossTenantIsolated_withSameTenantPositiveControl() {
        // Warehouse places S1: the tree and a place's detail are the caller's own places only.
        UUID otherTenant = UUID.randomUUID(), otherLoc = UUID.randomUUID(), otherZone = UUID.randomUUID();
        UUID myZone = UUID.randomUUID(), myShelf = UUID.randomUUID(), myRack = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name, places_enabled) VALUES (?, 'Cov Places Other', true)", otherTenant);
        jdbc.update("INSERT INTO locations (id, tenant_id, name, is_fulfillment) VALUES (?, ?, 'Cov Places Other WH', true)",
                    otherLoc, otherTenant);
        jdbc.update("INSERT INTO bins (id, tenant_id, location_id, kind, code, scan_code) VALUES (?, ?, ?, 'zone', 'ZOTHER', 'Q900001')",
                    otherZone, otherTenant, otherLoc);
        jdbc.update("UPDATE tenants SET places_enabled = true WHERE id = ?", tenantId);
        jdbc.update("INSERT INTO bins (id, tenant_id, location_id, kind, code, scan_code) VALUES (?, ?, ?, 'zone', 'ZMINE', 'Q900002')",
                    myZone, tenantId, locationId);
        jdbc.update("INSERT INTO bins (id, tenant_id, location_id, kind, parent_id, parent_kind, code, scan_code) " +
                    "VALUES (?, ?, ?, 'rack', ?, 'zone', 'ZMINE-R01', 'Q900003')", myRack, tenantId, locationId, myZone);
        jdbc.update("INSERT INTO bins (id, tenant_id, location_id, kind, parent_id, parent_kind, code, scan_code) " +
                    "VALUES (?, ?, ?, 'shelf', ?, 'rack', 'ZMINE-R01-S1', 'Q900004')", myShelf, tenantId, locationId, myRack);
        try {
            ResponseEntity<String> tree = get("/api/v1/places", String.class);
            assertThat(tree.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(tree.getBody()).as("same-tenant positive control").contains("ZMINE-R01-S1");
            assertThat(tree.getBody()).as("never another tenant's places").doesNotContain("ZOTHER");
            assertThat(get("/api/v1/places?locationId=" + otherLoc, String.class).getStatusCode())
                .as("another tenant's location").isEqualTo(HttpStatus.NOT_FOUND);
            ResponseEntity<String> mine = get("/api/v1/places/" + myShelf, String.class);
            assertThat(mine.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(mine.getBody()).contains("ZMINE-R01-S1");
            assertThat(get("/api/v1/places/" + otherZone, String.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        } finally {
            jdbc.update("DELETE FROM bins WHERE id IN (?, ?, ?)", myShelf, myRack, myZone);
            jdbc.update("UPDATE tenants SET places_enabled = false WHERE id = ?", tenantId);
            jdbc.update("DELETE FROM bins WHERE id = ?", otherZone);
            jdbc.update("DELETE FROM locations WHERE id = ?", otherLoc);
            jdbc.update("DELETE FROM tenants WHERE id = ?", otherTenant);
        }
    }

    @Test
    void lookupExchange_crossTenantIsolated_withSameTenantPositiveControl() {
        // C2: the original-order search and what can come back are the caller's own orders only.
        UUID otherTenant = UUID.randomUUID(), otherStore = UUID.randomUUID(), otherOrder = UUID.randomUUID();
        UUID mine = UUID.randomUUID();
        String myPiece = UlidGenerator.generate();
        jdbc.update("INSERT INTO tenants (id, name, generic_courier_enabled) VALUES (?, 'Cov LX Other', true)", otherTenant);
        jdbc.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status) " +
                    "VALUES (?, ?, 'shopify', 'cov-lx-other.myshopify.com', 'disconnected')", otherStore, otherTenant);
        jdbc.update("INSERT INTO orders (id, tenant_id, store_id, external_id, number, status, customer_name, placed_at) " +
                    "VALUES (?, ?, ?, 'EXT-CVG-LX-O', '#CVGLX2', 'delivered', 'CovLX Theirs', now())",
                    otherOrder, otherTenant, otherStore);
        jdbc.update("UPDATE tenants SET generic_courier_enabled = true WHERE id = ?", tenantId);
        jdbc.update("INSERT INTO orders (id, tenant_id, store_id, external_id, number, status, customer_name, placed_at) " +
                    "VALUES (?, ?, ?, 'EXT-CVG-LX-M', '#CVGLX1', 'delivered', 'CovLX Mine', now())", mine, tenantId, storeId);
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_order_id, last_event_at) " +
                    "VALUES (?, ?, ?, ?, 'P' || LPAD((abs(hashtext(?)) % 999999 + 1)::text, 6, '0'), 'delivered'::piece_status, ?, now())",
                    myPiece, tenantId, variantId, "PC-" + myPiece, myPiece, mine);
        try {
            ResponseEntity<String> found = get("/api/v1/lookup-exchange/orders?q=CovLX", String.class);
            assertThat(found.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(found.getBody()).as("same-tenant positive control").contains("#CVGLX1");
            assertThat(found.getBody()).as("never another tenant's orders").doesNotContain("#CVGLX2");
            ResponseEntity<String> rets = get("/api/v1/lookup-exchange/orders/" + mine + "/returnables", String.class);
            assertThat(rets.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(rets.getBody()).contains(myPiece);
            assertThat(get("/api/v1/lookup-exchange/orders/" + otherOrder + "/returnables", String.class).getStatusCode())
                .as("another tenant's order").isEqualTo(HttpStatus.NOT_FOUND);
        } finally {
            jdbc.update("DELETE FROM pieces WHERE id = ?", myPiece);
            jdbc.update("DELETE FROM orders WHERE id = ?", mine);
            jdbc.update("UPDATE tenants SET generic_courier_enabled = false WHERE id = ?", tenantId);
            jdbc.update("DELETE FROM orders WHERE id = ?", otherOrder);
            jdbc.update("DELETE FROM stores WHERE id = ?", otherStore);
            jdbc.update("DELETE FROM tenants WHERE id = ?", otherTenant);
        }
    }

    @Test
    void pickPlaces_crossTenantIsolated_withSameTenantPositiveControl() {
        // Warehouse places S3: an order's / a variant's places are the caller's own. Over HTTP (GET + both POST
        // batches), then the GET's read again on an app_user connection under RLS (no BYPASSRLS).
        UUID otherTenant = UUID.randomUUID(), otherLoc = UUID.randomUUID(), otherStore = UUID.randomUUID();
        UUID otherProduct = UUID.randomUUID(), otherVariant = UUID.randomUUID(), otherOrder = UUID.randomUUID();
        UUID otherZone = UUID.randomUUID(), otherRack = UUID.randomUUID(), otherShelf = UUID.randomUUID();
        UUID myZone = UUID.randomUUID(), myRack = UUID.randomUUID(), myShelf = UUID.randomUUID();
        UUID myOrder = UUID.randomUUID();
        String myPiece = "01COVPKP00000000000000MINE", otherPiece = "01COVPKP0000000000000OTHER";
        jdbc.update("INSERT INTO tenants (id, name, places_enabled) VALUES (?, 'Cov PickPlaces Other', true)", otherTenant);
        jdbc.update("INSERT INTO locations (id, tenant_id, name, is_fulfillment) VALUES (?, ?, 'Cov PickPlaces Other WH', true)",
                    otherLoc, otherTenant);
        jdbc.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status) " +
                    "VALUES (?, ?, 'shopify', 'cov-pkp-other.myshopify.com', 'disconnected')", otherStore, otherTenant);
        jdbc.update("INSERT INTO products (id, tenant_id, store_id, external_id, title, status) " +
                    "VALUES (?, ?, ?, 'COV-PKP-P', 'Their Tee', 'active')", otherProduct, otherTenant, otherStore);
        jdbc.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku) " +
                    "VALUES (?, ?, ?, 'COV-PKP-V', 'M', 'COV-PKP-THEIRS')", otherVariant, otherTenant, otherProduct);
        jdbc.update("INSERT INTO bins (id, tenant_id, location_id, kind, code, scan_code) VALUES (?, ?, ?, 'zone', 'KZOTHER', 'Q920001')",
                    otherZone, otherTenant, otherLoc);
        jdbc.update("INSERT INTO bins (id, tenant_id, location_id, kind, parent_id, parent_kind, code, scan_code) " +
                    "VALUES (?, ?, ?, 'rack', ?, 'zone', 'KZOTHER-R01', 'Q920002')", otherRack, otherTenant, otherLoc, otherZone);
        jdbc.update("INSERT INTO bins (id, tenant_id, location_id, kind, parent_id, parent_kind, code, scan_code) " +
                    "VALUES (?, ?, ?, 'shelf', ?, 'rack', 'KZOTHER-R01-S1', 'Q920003')", otherShelf, otherTenant, otherLoc, otherRack);
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, status, barcode, short_code, current_location_id, bin_id) " +
                    "VALUES (?, ?, ?, 'available', ?, 'P920001', ?, ?)", otherPiece, otherTenant, otherVariant, "PC-" + otherPiece,
                    otherLoc, otherShelf);
        jdbc.update("INSERT INTO orders (id, tenant_id, store_id, external_id, number, status, customer_name, placed_at) " +
                    "VALUES (?, ?, ?, 'EXT-CVG-PKP-O', '#CVGPKP2', 'new', 'CovPKP Theirs', now())", otherOrder, otherTenant, otherStore);
        jdbc.update("INSERT INTO order_items (tenant_id, order_id, variant_id, quantity) VALUES (?, ?, ?, 1)",
                    otherTenant, otherOrder, otherVariant);

        jdbc.update("UPDATE tenants SET places_enabled = true WHERE id = ?", tenantId);
        jdbc.update("INSERT INTO bins (id, tenant_id, location_id, kind, code, scan_code) VALUES (?, ?, ?, 'zone', 'KZMINE', 'Q920004')",
                    myZone, tenantId, locationId);
        jdbc.update("INSERT INTO bins (id, tenant_id, location_id, kind, parent_id, parent_kind, code, scan_code) " +
                    "VALUES (?, ?, ?, 'rack', ?, 'zone', 'KZMINE-R01', 'Q920005')", myRack, tenantId, locationId, myZone);
        jdbc.update("INSERT INTO bins (id, tenant_id, location_id, kind, parent_id, parent_kind, code, scan_code) " +
                    "VALUES (?, ?, ?, 'shelf', ?, 'rack', 'KZMINE-R01-S1', 'Q920006')", myShelf, tenantId, locationId, myRack);
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, status, barcode, short_code, current_location_id, bin_id) " +
                    "VALUES (?, ?, ?, 'available', ?, 'P920002', ?, ?)", myPiece, tenantId, variantId, "PC-" + myPiece,
                    locationId, myShelf);
        jdbc.update("INSERT INTO orders (id, tenant_id, store_id, external_id, number, status, customer_name, placed_at) " +
                    "VALUES (?, ?, ?, 'EXT-CVG-PKP-M', '#CVGPKP1', 'new', 'CovPKP Mine', now())", myOrder, tenantId, storeId);
        jdbc.update("INSERT INTO order_items (tenant_id, order_id, variant_id, quantity) VALUES (?, ?, ?, 2)",
                    tenantId, myOrder, variantId);
        try {
            ResponseEntity<String> mine = get("/api/v1/fulfill/" + myOrder + "/places", String.class);
            assertThat(mine.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(mine.getBody()).as("same-tenant positive control").contains("KZMINE-R01-S1").contains(variantId.toString());
            assertThat(get("/api/v1/fulfill/" + otherOrder + "/places", String.class).getStatusCode())
                .as("another tenant's order: the same 404 as an unknown one").isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(get("/api/v1/fulfill/" + UUID.randomUUID() + "/places", String.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);

            ResponseEntity<String> variants = postJson("/api/v1/fulfill/places/variants",
                Map.of("variantIds", List.of(variantId, otherVariant, UUID.randomUUID())));
            assertThat(variants.getStatusCode()).as("unknown / another tenant's ids are no error").isEqualTo(HttpStatus.OK);
            assertThat(variants.getBody()).as("same-tenant positive control").contains("KZMINE-R01-S1");
            assertThat(variants.getBody()).as("never another tenant's places").doesNotContain("KZOTHER");
            assertThat(variants.getBody()).as("their variant reads as nothing, like an unknown one")
                .contains("{\"variantId\":\"" + otherVariant + "\",\"places\":[],\"noPlaceCount\":0}");

            ResponseEntity<String> orders = postJson("/api/v1/fulfill/places/orders",
                Map.of("orderIds", List.of(otherOrder, UUID.randomUUID(), myOrder)));
            assertThat(orders.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(orders.getBody()).as("same-tenant positive control").contains(myOrder.toString()).contains("KZMINE-R01-S1");
            assertThat(orders.getBody()).as("another tenant's / an unknown order is left out")
                .doesNotContain(otherOrder.toString()).doesNotContain("KZOTHER").doesNotContain("COV-PKP");

            // The same read as app_user under RLS.
            var appDs = new com.traceability.tenancy.TenantAwareDataSource(
                new org.springframework.jdbc.datasource.DriverManagerDataSource(POSTGRES.getJdbcUrl(), "app_user", "testpw"));
            var app = new com.traceability.places.PickPlacesService(new JdbcTemplate(appDs));
            var tx = new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(appDs));
            com.traceability.tenancy.TenantContext.set(tenantId);
            try {
                var own = tx.execute(s -> app.order(myOrder));
                assertThat(own.lines()).as("same-tenant positive control (app_user)").hasSize(1);
                assertThat(own.lines().get(0).places()).extracting(com.traceability.places.PickPlacesService.PlaceCount::code)
                    .containsExactly("KZMINE-R01-S1");
                org.assertj.core.api.Assertions.assertThatThrownBy(() -> tx.execute(s -> app.order(otherOrder)))
                    .as("another tenant's order is invisible to app_user")
                    .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
                var theirs = tx.execute(s -> app.variants(List.of(otherVariant))).variants().get(0);
                assertThat(theirs.places()).isEmpty();
                assertThat(theirs.noPlaceCount()).isZero();
            } finally {
                com.traceability.tenancy.TenantContext.clear();
            }
        } finally {
            jdbc.update("DELETE FROM order_items WHERE order_id IN (?, ?)", myOrder, otherOrder);
            jdbc.update("DELETE FROM orders WHERE id IN (?, ?)", myOrder, otherOrder);
            jdbc.update("DELETE FROM pieces WHERE id IN (?, ?)", myPiece, otherPiece);
            jdbc.update("DELETE FROM bins WHERE id IN (?, ?, ?)", myShelf, myRack, myZone);
            jdbc.update("DELETE FROM bins WHERE id IN (?, ?, ?)", otherShelf, otherRack, otherZone);
            jdbc.update("UPDATE tenants SET places_enabled = false WHERE id = ?", tenantId);
            jdbc.update("DELETE FROM variants WHERE id = ?", otherVariant);
            jdbc.update("DELETE FROM products WHERE id = ?", otherProduct);
            jdbc.update("DELETE FROM stores WHERE id = ?", otherStore);
            jdbc.update("DELETE FROM locations WHERE id = ?", otherLoc);
            jdbc.update("DELETE FROM tenants WHERE id = ?", otherTenant);
        }
    }

    @Test
    void putAwayLists_crossTenantIsolated_withSameTenantPositiveControl() {
        // Warehouse places S4: a put-away list (receipt / return session / transfer), a session's list and a
        // transfer's sent pieces are the caller's own. Another tenant's receipt / session / transfer reads as the
        // same 404 as an unknown id. Over HTTP, then the list read again on an app_user connection under RLS.
        UUID otherTenant = UUID.randomUUID(), otherLoc = UUID.randomUUID(), otherStore = UUID.randomUUID();
        UUID otherProduct = UUID.randomUUID(), otherVariant = UUID.randomUUID(), otherUser = UUID.randomUUID();
        UUID otherReceipt = UUID.randomUUID(), otherReturns = UUID.randomUUID(), otherTransfer = UUID.randomUUID();
        UUID otherLine = UUID.randomUUID(), otherDest = UUID.randomUUID(), otherSession = UUID.randomUUID();
        UUID myZone = UUID.randomUUID(), myRack = UUID.randomUUID(), myShelf = UUID.randomUUID(), myDest = UUID.randomUUID();
        UUID myReceipt = UUID.randomUUID(), myReturns = UUID.randomUUID(), myTransfer = UUID.randomUUID();
        UUID myLine = UUID.randomUUID(), mySession = UUID.randomUUID();
        String received = "01COVPAL0000000000000RECVD", restocked = "01COVPAL0000000000000RESTK";
        String back = "01COVPAL00000000000000BACK", theirs = "01COVPAL0000000000000THEIR";
        jdbc.update("INSERT INTO tenants (id, name, places_enabled) VALUES (?, 'Cov PutAwayLists Other', true)", otherTenant);
        jdbc.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role) " +
                    "VALUES (?, ?, 'Other', 'cov-pal-other@test.com', 'h', 'owner')", otherUser, otherTenant);
        jdbc.update("INSERT INTO locations (id, tenant_id, name, is_fulfillment) VALUES (?, ?, 'Cov PAL Other WH', true)",
                    otherLoc, otherTenant);
        jdbc.update("INSERT INTO locations (id, tenant_id, name) VALUES (?, ?, 'Cov PAL Other Showroom')", otherDest, otherTenant);
        jdbc.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status) " +
                    "VALUES (?, ?, 'shopify', 'cov-pal-other.myshopify.com', 'disconnected')", otherStore, otherTenant);
        jdbc.update("INSERT INTO products (id, tenant_id, store_id, external_id, title, status) " +
                    "VALUES (?, ?, ?, 'COV-PAL-P', 'Their Tee', 'active')", otherProduct, otherTenant, otherStore);
        jdbc.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku) " +
                    "VALUES (?, ?, ?, 'COV-PAL-V', 'M', 'COV-PAL-THEIRS')", otherVariant, otherTenant, otherProduct);
        jdbc.update("INSERT INTO receipts (id, tenant_id, location_id, status, finalized_at) VALUES (?, ?, ?, 'finalized', now())",
                    otherReceipt, otherTenant, otherLoc);
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, status, barcode, short_code, current_location_id, receipt_id) " +
                    "VALUES (?, ?, ?, 'available', ?, 'P930011', ?, ?)", theirs, otherTenant, otherVariant, "PC-" + theirs,
                    otherLoc, otherReceipt);
        jdbc.update("INSERT INTO return_sessions (id, tenant_id, status, opened_by, closed_at) VALUES (?, ?, 'closed', ?, now())",
                    otherReturns, otherTenant, otherUser);
        jdbc.update("INSERT INTO return_session_items (tenant_id, session_id, piece_id, scan_source, disposition) " +
                    "VALUES (?, ?, ?, 'barcode', 'restocked')", otherTenant, otherReturns, theirs);
        jdbc.update("INSERT INTO transfers (id, tenant_id, transfer_type, destination_location_id, status, created_by) " +
                    "VALUES (?, ?, 'showroom', ?, 'reconciling', ?)", otherTransfer, otherTenant, otherDest, otherUser);
        jdbc.update("INSERT INTO transfer_lines (id, tenant_id, transfer_id, variant_id, qty_out, qty_returned_good) " +
                    "VALUES (?, ?, ?, ?, 1, 1)", otherLine, otherTenant, otherTransfer, otherVariant);
        jdbc.update("INSERT INTO transfer_pieces (tenant_id, transfer_id, line_id, piece_id, outcome) VALUES (?, ?, ?, ?, 'returned_good')",
                    otherTenant, otherTransfer, otherLine, theirs);
        jdbc.update("INSERT INTO put_away_sessions (id, tenant_id, location_id, source, source_id, opened_by) " +
                    "VALUES (?, ?, ?, 'receiving', ?, ?)", otherSession, otherTenant, otherLoc, otherReceipt, otherUser);

        jdbc.update("UPDATE tenants SET places_enabled = true WHERE id = ?", tenantId);
        jdbc.update("INSERT INTO locations (id, tenant_id, name) VALUES (?, ?, 'Cov PAL Showroom')", myDest, tenantId);
        jdbc.update("INSERT INTO bins (id, tenant_id, location_id, kind, code, scan_code) VALUES (?, ?, ?, 'zone', 'LZMINE', 'Q930004')",
                    myZone, tenantId, locationId);
        jdbc.update("INSERT INTO bins (id, tenant_id, location_id, kind, parent_id, parent_kind, code, scan_code) " +
                    "VALUES (?, ?, ?, 'rack', ?, 'zone', 'LZMINE-R01', 'Q930005')", myRack, tenantId, locationId, myZone);
        jdbc.update("INSERT INTO bins (id, tenant_id, location_id, kind, parent_id, parent_kind, code, scan_code) " +
                    "VALUES (?, ?, ?, 'shelf', ?, 'rack', 'LZMINE-R01-S1', 'Q930006')", myShelf, tenantId, locationId, myRack);
        jdbc.update("INSERT INTO receipts (id, tenant_id, location_id, status, finalized_at, reference) " +
                    "VALUES (?, ?, ?, 'finalized', now(), 'COV-PAL-PO')", myReceipt, tenantId, locationId);
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, status, barcode, short_code, current_location_id, receipt_id) " +
                    "VALUES (?, ?, ?, 'available', ?, 'P930012', ?, ?)", received, tenantId, variantId, "PC-" + received,
                    locationId, myReceipt);
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, status, barcode, short_code, current_location_id) " +
                    "VALUES (?, ?, ?, 'available', ?, 'P930013', ?)", restocked, tenantId, variantId, "PC-" + restocked, locationId);
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, status, barcode, short_code, current_location_id) " +
                    "VALUES (?, ?, ?, 'available', ?, 'P930014', ?)", back, tenantId, variantId, "PC-" + back, locationId);
        jdbc.update("INSERT INTO return_sessions (id, tenant_id, status, opened_by, closed_at) VALUES (?, ?, 'closed', ?, now())",
                    myReturns, tenantId, ownerUserId);
        jdbc.update("INSERT INTO return_session_items (tenant_id, session_id, piece_id, scan_source, disposition) " +
                    "VALUES (?, ?, ?, 'barcode', 'restocked')", tenantId, myReturns, restocked);
        jdbc.update("INSERT INTO transfers (id, tenant_id, transfer_type, destination_location_id, status, created_by) " +
                    "VALUES (?, ?, 'showroom', ?, 'reconciling', ?)", myTransfer, tenantId, myDest, ownerUserId);
        jdbc.update("INSERT INTO transfer_lines (id, tenant_id, transfer_id, variant_id, qty_out, qty_returned_good) " +
                    "VALUES (?, ?, ?, ?, 1, 1)", myLine, tenantId, myTransfer, variantId);
        jdbc.update("INSERT INTO transfer_pieces (tenant_id, transfer_id, line_id, piece_id, outcome) VALUES (?, ?, ?, ?, 'returned_good')",
                    tenantId, myTransfer, myLine, back);
        jdbc.update("INSERT INTO put_away_sessions (id, tenant_id, location_id, source, source_id, opened_by) " +
                    "VALUES (?, ?, ?, 'receiving', ?, ?)", mySession, tenantId, locationId, myReceipt, ownerUserId);
        try {
            ResponseEntity<String> receipt = get("/api/v1/put-away/lists/receiving/" + myReceipt, String.class);
            assertThat(receipt.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(receipt.getBody()).as("same-tenant positive control").contains("P930012").contains("COV-PAL-PO");
            assertThat(receipt.getBody()).doesNotContain("P930011").doesNotContain("THEIRS");
            assertThat(get("/api/v1/put-away/lists/receiving/" + otherReceipt, String.class).getStatusCode())
                .as("another tenant's receipt: the same 404 as an unknown one").isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(get("/api/v1/put-away/lists/receiving/" + UUID.randomUUID(), String.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);

            ResponseEntity<String> returns = get("/api/v1/put-away/lists/return_session/" + myReturns, String.class);
            assertThat(returns.getBody()).as("same-tenant positive control").contains("P930013").doesNotContain("P930011");
            assertThat(get("/api/v1/put-away/lists/return_session/" + otherReturns, String.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);

            ResponseEntity<String> transfer = get("/api/v1/put-away/lists/transfer/" + myTransfer, String.class);
            assertThat(transfer.getBody()).as("same-tenant positive control").contains("P930014").doesNotContain("P930011");
            assertThat(get("/api/v1/put-away/lists/transfer/" + otherTransfer, String.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);

            ResponseEntity<String> sessionList = get("/api/v1/put-away/sessions/" + mySession + "/list", String.class);
            assertThat(sessionList.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(sessionList.getBody()).as("same-tenant positive control").contains("\"scoped\":true").contains("P930012");
            assertThat(get("/api/v1/put-away/sessions/" + otherSession + "/list", String.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);

            // The same list read as app_user under RLS.
            var appDs = new com.traceability.tenancy.TenantAwareDataSource(
                new org.springframework.jdbc.datasource.DriverManagerDataSource(POSTGRES.getJdbcUrl(), "app_user", "testpw"));
            var appJdbc = new JdbcTemplate(appDs);
            var app = new com.traceability.places.PutAwayListService(appJdbc,
                new com.traceability.places.PutAwayService(appJdbc, new com.traceability.inventory.InventoryLedger(appJdbc)));
            var tx = new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(appDs));
            com.traceability.tenancy.TenantContext.set(tenantId);
            try {
                var own = tx.execute(s -> app.list("receiving", myReceipt, ownerUserId, true));
                assertThat(own.pieces()).as("same-tenant positive control (app_user)")
                    .extracting(com.traceability.places.PutAwayListService.ListPiece::code).containsExactly("P930012");
                for (var source : List.of(Map.entry("receiving", otherReceipt), Map.entry("return_session", otherReturns),
                        Map.entry("transfer", otherTransfer))) {
                    org.assertj.core.api.Assertions.assertThatThrownBy(
                            () -> tx.execute(s -> app.list(source.getKey(), source.getValue(), ownerUserId, true)))
                        .as("another tenant's " + source.getKey() + " is invisible to app_user")
                        .isInstanceOf(com.traceability.places.PlaceException.class);
                }
                org.assertj.core.api.Assertions.assertThatThrownBy(() -> tx.execute(s -> app.sessionList(otherSession, otherUser)))
                    .isInstanceOf(com.traceability.places.PlaceException.class);
            } finally {
                com.traceability.tenancy.TenantContext.clear();
            }
        } finally {
            jdbc.update("DELETE FROM put_away_session_pieces WHERE session_id IN (?, ?)", mySession, otherSession);
            jdbc.update("DELETE FROM put_away_sessions WHERE id IN (?, ?)", mySession, otherSession);
            jdbc.update("DELETE FROM put_away_sessions WHERE tenant_id = ? AND source <> 'manual'", tenantId);
            jdbc.update("DELETE FROM transfer_pieces WHERE transfer_id IN (?, ?)", myTransfer, otherTransfer);
            jdbc.update("DELETE FROM transfer_lines WHERE id IN (?, ?)", myLine, otherLine);
            jdbc.update("DELETE FROM transfers WHERE id IN (?, ?)", myTransfer, otherTransfer);
            jdbc.update("DELETE FROM return_session_items WHERE session_id IN (?, ?)", myReturns, otherReturns);
            jdbc.update("DELETE FROM return_sessions WHERE id IN (?, ?)", myReturns, otherReturns);
            jdbc.update("DELETE FROM pieces WHERE id IN (?, ?, ?, ?)", received, restocked, back, theirs);
            jdbc.update("DELETE FROM receipts WHERE id IN (?, ?)", myReceipt, otherReceipt);
            jdbc.update("DELETE FROM bins WHERE id IN (?, ?, ?)", myShelf, myRack, myZone);
            jdbc.update("UPDATE tenants SET places_enabled = false WHERE id = ?", tenantId);
            jdbc.update("DELETE FROM variants WHERE id = ?", otherVariant);
            jdbc.update("DELETE FROM products WHERE id = ?", otherProduct);
            jdbc.update("DELETE FROM stores WHERE id = ?", otherStore);
            jdbc.update("DELETE FROM locations WHERE id IN (?, ?, ?)", otherLoc, otherDest, myDest);
            jdbc.update("DELETE FROM users WHERE id = ?", otherUser);
            jdbc.update("DELETE FROM tenants WHERE id = ?", otherTenant);
        }
    }

    @Test
    void placesS5_crossTenantIsolated_withSameTenantPositiveControl() {
        // Warehouse places S5: a one-place count and "Where is it" are the caller's own. Another tenant's count /
        // variant reads as the same 404 as an unknown id. Over HTTP, then read again as app_user under RLS.
        UUID otherTenant = UUID.randomUUID(), otherLoc = UUID.randomUUID(), otherStore = UUID.randomUUID();
        UUID otherProduct = UUID.randomUUID(), otherVariant = UUID.randomUUID(), otherUser = UUID.randomUUID();
        UUID otherZone = UUID.randomUUID(), otherRack = UUID.randomUUID(), otherShelf = UUID.randomUUID();
        UUID myZone = UUID.randomUUID(), myRack = UUID.randomUUID(), myShelf = UUID.randomUUID();
        UUID myCount = UUID.randomUUID(), otherCount = UUID.randomUUID();
        String mine = "01COVS5P00000000000000MINE", theirs = "01COVS5P0000000000000THEIR";
        jdbc.update("INSERT INTO tenants (id, name, places_enabled) VALUES (?, 'Cov S5 Other', true)", otherTenant);
        jdbc.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role) " +
                    "VALUES (?, ?, 'Other', 'cov-s5-other@test.com', 'h', 'owner')", otherUser, otherTenant);
        jdbc.update("INSERT INTO locations (id, tenant_id, name, is_fulfillment) VALUES (?, ?, 'Cov S5 Other WH', true)",
                    otherLoc, otherTenant);
        jdbc.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status) " +
                    "VALUES (?, ?, 'shopify', 'cov-s5-other.myshopify.com', 'disconnected')", otherStore, otherTenant);
        jdbc.update("INSERT INTO products (id, tenant_id, store_id, external_id, title, status) " +
                    "VALUES (?, ?, ?, 'COV-S5-P', 'Their Tee', 'active')", otherProduct, otherTenant, otherStore);
        jdbc.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku) " +
                    "VALUES (?, ?, ?, 'COV-S5-V', 'M', 'COV-S5-THEIRS')", otherVariant, otherTenant, otherProduct);
        jdbc.update("INSERT INTO bins (id, tenant_id, location_id, kind, code, scan_code) VALUES (?, ?, ?, 'zone', 'S5THEIRS', 'Q931001')",
                    otherZone, otherTenant, otherLoc);
        jdbc.update("INSERT INTO bins (id, tenant_id, location_id, kind, parent_id, parent_kind, code, scan_code) " +
                    "VALUES (?, ?, ?, 'rack', ?, 'zone', 'S5THEIRS-R01', 'Q931002')", otherRack, otherTenant, otherLoc, otherZone);
        jdbc.update("INSERT INTO bins (id, tenant_id, location_id, kind, parent_id, parent_kind, code, scan_code) " +
                    "VALUES (?, ?, ?, 'shelf', ?, 'rack', 'S5THEIRS-R01-S1', 'Q931003')", otherShelf, otherTenant, otherLoc, otherRack);
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, status, barcode, short_code, current_location_id, bin_id) " +
                    "VALUES (?, ?, ?, 'available', ?, 'P931011', ?, ?)", theirs, otherTenant, otherVariant, "PC-" + theirs,
                    otherLoc, otherShelf);
        jdbc.update("INSERT INTO place_counts (id, tenant_id, location_id, bin_id, opened_by) VALUES (?, ?, ?, ?, ?)",
                    otherCount, otherTenant, otherLoc, otherShelf, otherUser);

        jdbc.update("UPDATE tenants SET places_enabled = true WHERE id = ?", tenantId);
        jdbc.update("INSERT INTO bins (id, tenant_id, location_id, kind, code, scan_code) VALUES (?, ?, ?, 'zone', 'S5MINE', 'Q931004')",
                    myZone, tenantId, locationId);
        jdbc.update("INSERT INTO bins (id, tenant_id, location_id, kind, parent_id, parent_kind, code, scan_code) " +
                    "VALUES (?, ?, ?, 'rack', ?, 'zone', 'S5MINE-R01', 'Q931005')", myRack, tenantId, locationId, myZone);
        jdbc.update("INSERT INTO bins (id, tenant_id, location_id, kind, parent_id, parent_kind, code, scan_code) " +
                    "VALUES (?, ?, ?, 'shelf', ?, 'rack', 'S5MINE-R01-S1', 'Q931006')", myShelf, tenantId, locationId, myRack);
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, status, barcode, short_code, current_location_id, bin_id) " +
                    "VALUES (?, ?, ?, 'available', ?, 'P931012', ?, ?)", mine, tenantId, variantId, "PC-" + mine, locationId, myShelf);
        jdbc.update("INSERT INTO place_counts (id, tenant_id, location_id, bin_id, opened_by) VALUES (?, ?, ?, ?, ?)",
                    myCount, tenantId, locationId, myShelf, ownerUserId);
        try {
            ResponseEntity<String> count = get("/api/v1/place-counts/" + myCount, String.class);
            assertThat(count.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(count.getBody()).as("same-tenant positive control").contains("S5MINE-R01-S1").contains("P931012");
            assertThat(count.getBody()).doesNotContain("P931011").doesNotContain("S5THEIRS");
            assertThat(get("/api/v1/place-counts/" + otherCount, String.class).getStatusCode())
                .as("another tenant's count: the same 404 as an unknown one").isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(get("/api/v1/place-counts/" + UUID.randomUUID(), String.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

            ResponseEntity<String> where = get("/api/v1/places/where/" + variantId, String.class);
            assertThat(where.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(where.getBody()).as("same-tenant positive control").contains("S5MINE-R01-S1").doesNotContain("S5THEIRS");
            assertThat(get("/api/v1/places/where/" + otherVariant, String.class).getStatusCode())
                .as("another tenant's variant: 404").isEqualTo(HttpStatus.NOT_FOUND);

            var appDs = new com.traceability.tenancy.TenantAwareDataSource(
                new org.springframework.jdbc.datasource.DriverManagerDataSource(POSTGRES.getJdbcUrl(), "app_user", "testpw"));
            var appJdbc = new JdbcTemplate(appDs);
            var counts = new com.traceability.places.PlaceCountService(appJdbc, new com.traceability.inventory.InventoryLedger(appJdbc));
            var whereIs = new com.traceability.places.WhereIsItService(appJdbc);
            var tx = new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(appDs));
            com.traceability.tenancy.TenantContext.set(tenantId);
            try {
                var own = tx.execute(s -> counts.get(myCount));
                assertThat(own.notFoundPieces()).as("same-tenant positive control (app_user)")
                    .extracting(com.traceability.places.PlaceCountService.CountPiece::code).containsExactly("P931012");
                org.assertj.core.api.Assertions.assertThatThrownBy(() -> tx.execute(s -> counts.get(otherCount)))
                    .as("another tenant's count is invisible to app_user")
                    .isInstanceOf(com.traceability.places.PlaceException.class);
                var w = tx.execute(s -> whereIs.where(variantId));
                assertThat(w.locations()).flatExtracting(com.traceability.places.WhereIsItService.LocationStock::places)
                    .extracting(com.traceability.places.WhereIsItService.PlaceStock::code).containsExactly("S5MINE-R01-S1");
                org.assertj.core.api.Assertions.assertThatThrownBy(() -> tx.execute(s -> whereIs.where(otherVariant)))
                    .as("another tenant's variant is invisible to app_user")
                    .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
            } finally {
                com.traceability.tenancy.TenantContext.clear();
            }
        } finally {
            jdbc.update("DELETE FROM place_count_scans WHERE count_id IN (?, ?)", myCount, otherCount);
            jdbc.update("DELETE FROM place_counts WHERE id IN (?, ?)", myCount, otherCount);
            jdbc.update("DELETE FROM pieces WHERE id IN (?, ?)", mine, theirs);
            jdbc.update("DELETE FROM bins WHERE id IN (?, ?, ?, ?, ?, ?)", myShelf, myRack, myZone, otherShelf, otherRack, otherZone);
            jdbc.update("UPDATE tenants SET places_enabled = false WHERE id = ?", tenantId);
            jdbc.update("DELETE FROM variants WHERE id = ?", otherVariant);
            jdbc.update("DELETE FROM products WHERE id = ?", otherProduct);
            jdbc.update("DELETE FROM stores WHERE id = ?", otherStore);
            jdbc.update("DELETE FROM locations WHERE id = ?", otherLoc);
            jdbc.update("DELETE FROM users WHERE id = ?", otherUser);
            jdbc.update("DELETE FROM tenants WHERE id = ?", otherTenant);
        }
    }

    private ResponseEntity<String> postJson(String path, Object body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(ownerToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return rest.exchange(base() + path, HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
    }

    @Test
    void putAway_crossTenantIsolated_withSameTenantPositiveControl() {
        // Warehouse places S2: the waiting list, the places list, the badge count and a session are the caller's own.
        UUID otherTenant = UUID.randomUUID(), otherLoc = UUID.randomUUID(), otherZone = UUID.randomUUID();
        UUID otherRack = UUID.randomUUID(), otherShelf = UUID.randomUUID(), otherUser = UUID.randomUUID();
        UUID otherStore = UUID.randomUUID(), otherProduct = UUID.randomUUID(), otherVariant = UUID.randomUUID();
        UUID myZone = UUID.randomUUID(), myRack = UUID.randomUUID(), myShelf = UUID.randomUUID();
        UUID mySession = UUID.randomUUID(), otherSession = UUID.randomUUID();
        String myPiece = "01COVPAW00000000000000MINE", otherPiece = "01COVPAW0000000000000OTHER";
        jdbc.update("INSERT INTO tenants (id, name, places_enabled) VALUES (?, 'Cov PutAway Other', true)", otherTenant);
        jdbc.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role) " +
                    "VALUES (?, ?, 'Other', 'cov-paw-other@test.com', 'h', 'owner')", otherUser, otherTenant);
        jdbc.update("INSERT INTO locations (id, tenant_id, name, is_fulfillment) VALUES (?, ?, 'Cov PutAway Other WH', true)",
                    otherLoc, otherTenant);
        jdbc.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status) " +
                    "VALUES (?, ?, 'shopify', 'cov-paw-other.myshopify.com', 'disconnected')", otherStore, otherTenant);
        jdbc.update("INSERT INTO products (id, tenant_id, store_id, external_id, title, status) " +
                    "VALUES (?, ?, ?, 'COV-PAW-P', 'Their Tee', 'active')", otherProduct, otherTenant, otherStore);
        jdbc.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku) " +
                    "VALUES (?, ?, ?, 'COV-PAW-V', 'M', 'COV-PAW-THEIRS')", otherVariant, otherTenant, otherProduct);
        jdbc.update("INSERT INTO bins (id, tenant_id, location_id, kind, code, scan_code) VALUES (?, ?, ?, 'zone', 'PZOTHER', 'Q910001')",
                    otherZone, otherTenant, otherLoc);
        jdbc.update("INSERT INTO bins (id, tenant_id, location_id, kind, parent_id, parent_kind, code, scan_code) " +
                    "VALUES (?, ?, ?, 'rack', ?, 'zone', 'PZOTHER-R01', 'Q910002')", otherRack, otherTenant, otherLoc, otherZone);
        jdbc.update("INSERT INTO bins (id, tenant_id, location_id, kind, parent_id, parent_kind, code, scan_code) " +
                    "VALUES (?, ?, ?, 'shelf', ?, 'rack', 'PZOTHER-R01-S1', 'Q910003')", otherShelf, otherTenant, otherLoc, otherRack);
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, status, barcode, short_code, current_location_id) " +
                    "VALUES (?, ?, ?, 'available', ?, 'P910001', ?)", otherPiece, otherTenant, otherVariant, "PC-" + otherPiece, otherLoc);
        jdbc.update("INSERT INTO put_away_sessions (id, tenant_id, location_id, source, opened_by) VALUES (?, ?, ?, 'manual', ?)",
                    otherSession, otherTenant, otherLoc, otherUser);

        jdbc.update("UPDATE tenants SET places_enabled = true WHERE id = ?", tenantId);
        jdbc.update("INSERT INTO bins (id, tenant_id, location_id, kind, code, scan_code) VALUES (?, ?, ?, 'zone', 'PZMINE', 'Q910004')",
                    myZone, tenantId, locationId);
        jdbc.update("INSERT INTO bins (id, tenant_id, location_id, kind, parent_id, parent_kind, code, scan_code) " +
                    "VALUES (?, ?, ?, 'rack', ?, 'zone', 'PZMINE-R01', 'Q910005')", myRack, tenantId, locationId, myZone);
        jdbc.update("INSERT INTO bins (id, tenant_id, location_id, kind, parent_id, parent_kind, code, scan_code) " +
                    "VALUES (?, ?, ?, 'shelf', ?, 'rack', 'PZMINE-R01-S1', 'Q910006')", myShelf, tenantId, locationId, myRack);
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, status, barcode, short_code, current_location_id) " +
                    "VALUES (?, ?, ?, 'available', ?, 'P910002', ?)", myPiece, tenantId, variantId, "PC-" + myPiece, locationId);
        jdbc.update("INSERT INTO put_away_sessions (id, tenant_id, location_id, source, opened_by) VALUES (?, ?, ?, 'manual', ?)",
                    mySession, tenantId, locationId, ownerUserId);
        try {
            ResponseEntity<String> summary = get("/api/v1/put-away/summary", String.class);
            assertThat(summary.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(summary.getBody()).doesNotContain("Cov PutAway Other WH");
            ResponseEntity<String> waiting = get("/api/v1/put-away/waiting", String.class);
            assertThat(waiting.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(waiting.getBody()).as("same-tenant positive control").contains("P910002");
            assertThat(waiting.getBody()).as("never another tenant's pieces").doesNotContain("P910001").doesNotContain("THEIRS");
            assertThat(get("/api/v1/put-away/waiting?locationId=" + otherLoc, String.class).getStatusCode())
                .as("another tenant's location").isEqualTo(HttpStatus.NOT_FOUND);
            ResponseEntity<String> places = get("/api/v1/put-away/places", String.class);
            assertThat(places.getBody()).as("same-tenant positive control").contains("PZMINE-R01-S1").doesNotContain("PZOTHER");
            assertThat(get("/api/v1/put-away/places?locationId=" + otherLoc, String.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(get("/api/v1/put-away/sessions/" + mySession, String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
            ResponseEntity<String> open = get("/api/v1/put-away/sessions", String.class);
            assertThat(open.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(open.getBody()).as("same-tenant positive control").contains(mySession.toString())
                .doesNotContain(otherSession.toString());
            assertThat(get("/api/v1/put-away/sessions/" + otherSession, String.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        } finally {
            jdbc.update("DELETE FROM put_away_sessions WHERE id IN (?, ?)", mySession, otherSession);
            jdbc.update("DELETE FROM pieces WHERE id IN (?, ?)", myPiece, otherPiece);
            jdbc.update("DELETE FROM bins WHERE id IN (?, ?, ?)", myShelf, myRack, myZone);
            jdbc.update("DELETE FROM bins WHERE id IN (?, ?, ?)", otherShelf, otherRack, otherZone);
            jdbc.update("UPDATE tenants SET places_enabled = false WHERE id = ?", tenantId);
            jdbc.update("DELETE FROM variants WHERE id = ?", otherVariant);
            jdbc.update("DELETE FROM products WHERE id = ?", otherProduct);
            jdbc.update("DELETE FROM stores WHERE id = ?", otherStore);
            jdbc.update("DELETE FROM locations WHERE id = ?", otherLoc);
            jdbc.update("DELETE FROM users WHERE id = ?", otherUser);
            jdbc.update("DELETE FROM tenants WHERE id = ?", otherTenant);
        }
    }

    @Test
    void receivingImport_crossTenantIsolated_withSameTenantPositiveControl() {
        // Receiving import (slice 2b): the template lists the caller's variants only; preview and apply
        // answer 404 for another tenant's session, and work on the caller's own (positive control).
        UUID otherTenant = UUID.randomUUID(), otherStore = UUID.randomUUID(), otherProduct = UUID.randomUUID(),
             otherVariant = UUID.randomUUID(), otherUser = UUID.randomUUID(), otherSession = UUID.randomUUID();
        UUID mySession = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name) VALUES (?, 'Cov RI Other')", otherTenant);
        jdbc.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role) " +
                    "VALUES (?, ?, 'Cov RI', 'cov-ri-other@test.com', 'hash', 'owner')", otherUser, otherTenant);
        jdbc.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status) " +
                    "VALUES (?, ?, 'shopify', 'cov-ri-other.myshopify.com', 'disconnected')", otherStore, otherTenant);
        jdbc.update("INSERT INTO products (id, tenant_id, store_id, external_id, title, status) " +
                    "VALUES (?, ?, ?, 'P-CVG-RI-B', 'Other Tenant Gadget', 'active')", otherProduct, otherTenant, otherStore);
        jdbc.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku) " +
                    "VALUES (?, ?, ?, 'V-CVG-RI-B', 'Default Title', 'CVG-RI-OTHER')", otherVariant, otherTenant, otherProduct);
        jdbc.update("INSERT INTO receipts (id, tenant_id, reference, received_by, status) VALUES (?, ?, 'CVG-RI-B', ?, 'open')",
                    otherSession, otherTenant, otherUser);
        jdbc.update("INSERT INTO receipts (id, tenant_id, reference, received_by, location_id, status) " +
                    "VALUES (?, ?, 'CVG-RI-A', ?, ?, 'open')", mySession, tenantId, ownerUserId, locationId);
        byte[] csv = ("Handle,Title,Option1 Value,Option2 Value,Option3 Value,SKU,Location,On hand (current),On hand (new)\n" +
                      ",Coverage Widget,Default,,,CVG-001,Main,0,2\n").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        try {
            ResponseEntity<byte[]> template = get("/api/v1/receiving/import/template?format=csv", byte[].class);
            assertThat(template.getStatusCode()).isEqualTo(HttpStatus.OK);
            String body = new String(template.getBody(), java.nio.charset.StandardCharsets.UTF_8);
            assertThat(body).as("same-tenant positive control").contains("CVG-001");
            assertThat(body).as("another tenant's variants never listed").doesNotContain("CVG-RI-OTHER");

            ResponseEntity<Map> ownPreview = importPreview(mySession, csv);
            assertThat(ownPreview.getStatusCode()).as("own session previews").isEqualTo(HttpStatus.OK);
            assertThat((List<?>) ownPreview.getBody().get("matched")).hasSize(1);
            assertThat(importPreview(otherSession, csv).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

            Map<String, Object> lines = Map.of("lines", List.of(Map.of("variantId", variantId.toString(), "quantity", 2)));
            assertThat(importApply(mySession, lines).getStatusCode()).as("own session applies").isEqualTo(HttpStatus.OK);
            assertThat(importApply(otherSession, lines).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM receipt_lines WHERE receipt_id = ?", Integer.class, otherSession))
                .as("nothing written into another tenant's session").isZero();
        } finally {
            jdbc.update("DELETE FROM receipt_lines WHERE receipt_id IN (?, ?)", mySession, otherSession);
            jdbc.update("DELETE FROM receipts WHERE id IN (?, ?)", mySession, otherSession);
            jdbc.update("DELETE FROM variants WHERE id = ?", otherVariant);
            jdbc.update("DELETE FROM products WHERE id = ?", otherProduct);
            jdbc.update("DELETE FROM stores WHERE id = ?", otherStore);
            jdbc.update("DELETE FROM users WHERE id = ?", otherUser);
            jdbc.update("DELETE FROM tenants WHERE id = ?", otherTenant);
        }
    }

    private ResponseEntity<Map> importPreview(UUID session, byte[] file) {
        org.springframework.util.LinkedMultiValueMap<String, Object> body = new org.springframework.util.LinkedMultiValueMap<>();
        body.add("file", new org.springframework.core.io.ByteArrayResource(file) {
            @Override public String getFilename() { return "import.csv"; }
        });
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(ownerToken);
        h.setContentType(MediaType.MULTIPART_FORM_DATA);
        return rest.exchange(base() + "/api/v1/receiving/sessions/" + session + "/import/preview",
            HttpMethod.POST, new HttpEntity<>(body, h), Map.class);
    }

    private ResponseEntity<Map> importApply(UUID session, Object body) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(ownerToken);
        h.setContentType(MediaType.APPLICATION_JSON);
        return rest.exchange(base() + "/api/v1/receiving/sessions/" + session + "/import/apply",
            HttpMethod.POST, new HttpEntity<>(body, h), Map.class);
    }

    @Test
    void returnRequestPickupAreas_crossTenantIsolated_withSameTenantPositiveControl() {
        UUID mine = seedReturnRequest(tenantId, storeId, "RR-CVG6C7");
        UUID otherTenant = UUID.randomUUID(), otherStore = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name) VALUES (?, 'Cov Areas Other')", otherTenant);
        jdbc.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status) " +
                    "VALUES (?, ?, 'shopify', 'cov-areas-other.myshopify.com', 'disconnected')", otherStore, otherTenant);
        UUID theirs = seedReturnRequest(otherTenant, otherStore, "RR-CVG8D9");
        try {
            ResponseEntity<Map> own = get("/api/v1/return-requests/" + mine + "/pickup-areas", Map.class);
            assertThat(own.getStatusCode()).as("same-tenant positive control").isEqualTo(HttpStatus.OK);
            assertThat(own.getBody()).containsKeys("cityId", "districts", "selectedDistrictId", "editable");
            assertThat(get("/api/v1/return-requests/" + theirs + "/pickup-areas", Map.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        } finally {
            jdbc.update("DELETE FROM return_request_items WHERE tenant_id IN (?, ?)", tenantId, otherTenant);
            jdbc.update("DELETE FROM return_requests WHERE tenant_id IN (?, ?)", tenantId, otherTenant);
            jdbc.update("DELETE FROM orders WHERE tenant_id = ?", otherTenant);
            jdbc.update("DELETE FROM stores WHERE tenant_id = ?", otherTenant);
            jdbc.update("DELETE FROM tenants WHERE id = ?", otherTenant);
        }
    }

    /** P2 — GET /return-requests/{id}/refund-details returns only this tenant's request's decrypted details. */
    @Test
    void returnRequestRefundDetails_crossTenantIsolated_withSameTenantPositiveControl() {
        UUID mine = seedReturnRequest(tenantId, storeId, "RR-CVGRDK");
        UUID otherTenant = UUID.randomUUID(), otherStore = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name) VALUES (?, 'Cov Refund Details Other')", otherTenant);
        jdbc.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status) " +
                    "VALUES (?, ?, 'shopify', 'cov-refund-other.myshopify.com', 'disconnected')", otherStore, otherTenant);
        UUID theirs = seedReturnRequest(otherTenant, otherStore, "RR-CVGRDM");
        jdbc.update("UPDATE return_requests SET refund_method = 'wallet', refund_details_hint = '••••1111', " +
            "refund_details_encrypted = ? WHERE id = ?",
            refundCipher.encrypt(tenantId, mine, "{\"method\":\"wallet\",\"provider\":\"we_pay\",\"walletNumber\":\"01011111111\"}"), mine);
        jdbc.update("UPDATE return_requests SET refund_method = 'wallet', refund_details_hint = '••••2222', " +
            "refund_details_encrypted = ? WHERE id = ?",
            refundCipher.encrypt(otherTenant, theirs, "{\"method\":\"wallet\",\"provider\":\"we_pay\",\"walletNumber\":\"01022222222\"}"), theirs);
        try {
            ResponseEntity<Map> own = get("/api/v1/return-requests/" + mine + "/refund-details", Map.class);
            assertThat(own.getStatusCode()).as("same-tenant positive control").isEqualTo(HttpStatus.OK);
            assertThat(own.getBody()).containsEntry("walletNumber", "01011111111");
            ResponseEntity<String> other = get("/api/v1/return-requests/" + theirs + "/refund-details", String.class);
            assertThat(other.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(String.valueOf(other.getBody())).doesNotContain("01022222222");
        } finally {
            jdbc.update("DELETE FROM return_request_items WHERE tenant_id IN (?, ?)", tenantId, otherTenant);
            jdbc.update("DELETE FROM return_requests WHERE tenant_id IN (?, ?)", tenantId, otherTenant);
            jdbc.update("DELETE FROM orders WHERE tenant_id = ?", otherTenant);
            jdbc.update("DELETE FROM stores WHERE tenant_id = ?", otherTenant);
            jdbc.update("DELETE FROM tenants WHERE id = ?", otherTenant);
        }
    }

    /** P3 — GET /return-requests/{id}/photos/{photoId} returns only this tenant's request's photo. */
    @Test
    void returnRequestPhoto_crossTenantIsolated_withSameTenantPositiveControl() throws Exception {
        UUID mine = seedReturnRequest(tenantId, storeId, "RR-CVGPHK");
        UUID otherTenant = UUID.randomUUID(), otherStore = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name) VALUES (?, 'Cov Photos Other')", otherTenant);
        jdbc.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status) " +
                    "VALUES (?, ?, 'shopify', 'cov-photos-other.myshopify.com', 'disconnected')", otherStore, otherTenant);
        UUID theirs = seedReturnRequest(otherTenant, otherStore, "RR-CVGPHM");
        byte[] myBytes = covPng(java.awt.Color.RED), theirBytes = covPng(java.awt.Color.BLUE);
        UUID myPhoto = seedPhoto(tenantId, mine, myBytes), theirPhoto = seedPhoto(otherTenant, theirs, theirBytes);
        try {
            ResponseEntity<byte[]> own = get("/api/v1/return-requests/" + mine + "/photos/" + myPhoto, byte[].class);
            assertThat(own.getStatusCode()).as("same-tenant positive control").isEqualTo(HttpStatus.OK);
            assertThat(own.getBody()).isEqualTo(myBytes);
            assertThat(get("/api/v1/return-requests/" + theirs + "/photos/" + theirPhoto, byte[].class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(get("/api/v1/return-requests/" + mine + "/photos/" + theirPhoto, byte[].class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        } finally {
            jdbc.update("DELETE FROM return_request_photos WHERE tenant_id IN (?, ?)", tenantId, otherTenant);
            jdbc.update("DELETE FROM portal_assets WHERE tenant_id IN (?, ?) AND kind = 'photo'", tenantId, otherTenant);
            jdbc.update("DELETE FROM return_request_items WHERE tenant_id IN (?, ?)", tenantId, otherTenant);
            jdbc.update("DELETE FROM return_requests WHERE tenant_id IN (?, ?)", tenantId, otherTenant);
            jdbc.update("DELETE FROM orders WHERE tenant_id = ?", otherTenant);
            jdbc.update("DELETE FROM stores WHERE tenant_id = ?", otherTenant);
            jdbc.update("DELETE FROM tenants WHERE id = ?", otherTenant);
        }
    }

    private UUID seedPhoto(UUID tenant, UUID request, byte[] bytes) throws Exception {
        String sha = HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        UUID asset = jdbc.queryForObject(
            "INSERT INTO portal_assets (tenant_id, kind, content_type, bytes, size_bytes, width, height, sha256) " +
            "VALUES (?, 'photo', 'image/jpeg', ?, ?, 8, 8, ?) RETURNING id", UUID.class, tenant, bytes, bytes.length, sha);
        UUID order = jdbc.queryForObject("SELECT order_id FROM return_requests WHERE id = ?", UUID.class, request);
        return jdbc.queryForObject(
            "INSERT INTO return_request_photos (tenant_id, order_id, request_id, asset_id, content_type, size_bytes, width, height, " +
            "    sha256, claimed_at) VALUES (?, ?, ?, ?, 'image/jpeg', ?, 8, 8, ?, now()) RETURNING id",
            UUID.class, tenant, order, request, asset, bytes.length, sha);
    }

    @Test
    void privacyDataRequests_crossTenantIsolated_withSameTenantPositiveControl() {
        UUID otherTenant = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name) VALUES (?, 'Cov Privacy Other')", otherTenant);
        UUID mine = jdbc.queryForObject(
            "INSERT INTO customer_data_requests (tenant_id, webhook_event_id, shop_domain, shopify_customer_id) " +
            "VALUES (?, ?, 'cov-mine.myshopify.com', '111') RETURNING id", UUID.class, tenantId, UUID.randomUUID());
        UUID theirs = jdbc.queryForObject(
            "INSERT INTO customer_data_requests (tenant_id, webhook_event_id, shop_domain, shopify_customer_id) " +
            "VALUES (?, ?, 'cov-other.myshopify.com', '222') RETURNING id", UUID.class, otherTenant, UUID.randomUUID());
        try {
            ResponseEntity<String> list = get("/api/v1/privacy/data-requests", String.class);
            assertThat(list.getStatusCode()).as("same-tenant positive control").isEqualTo(HttpStatus.OK);
            assertThat(list.getBody()).contains(mine.toString()).doesNotContain(theirs.toString());
            assertThat(get("/api/v1/privacy/data-requests/" + mine + "/export", String.class).getStatusCode())
                .as("same-tenant positive control").isEqualTo(HttpStatus.OK);
            assertThat(get("/api/v1/privacy/data-requests/" + theirs + "/export", String.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        } finally {
            jdbc.update("DELETE FROM customer_data_requests WHERE tenant_id IN (?, ?)", tenantId, otherTenant);
            jdbc.update("DELETE FROM tenants WHERE id = ?", otherTenant);
        }
    }

    @Test
    void returnRequestRefundSuggestion_crossTenantIsolated_withSameTenantPositiveControl() {
        UUID mine = seedReturnRequest(tenantId, storeId, "RR-CVGR4F");
        UUID otherTenant = UUID.randomUUID(), otherStore = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name) VALUES (?, 'Cov Refund Other')", otherTenant);
        jdbc.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status) " +
                    "VALUES (?, ?, 'shopify', 'cov-refund-other.myshopify.com', 'disconnected')", otherStore, otherTenant);
        UUID theirs = seedReturnRequest(otherTenant, otherStore, "RR-CVGR5H");
        try {
            ResponseEntity<Map> own = get("/api/v1/return-requests/" + mine + "/refund-suggestion", Map.class);
            assertThat(own.getStatusCode()).as("same-tenant positive control").isEqualTo(HttpStatus.OK);
            assertThat(own.getBody()).containsKeys("amount", "currency", "source", "approximate", "lines");
            assertThat(get("/api/v1/return-requests/" + theirs + "/refund-suggestion", Map.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        } finally {
            jdbc.update("DELETE FROM return_request_items WHERE tenant_id IN (?, ?)", tenantId, otherTenant);
            jdbc.update("DELETE FROM return_requests WHERE tenant_id IN (?, ?)", tenantId, otherTenant);
            jdbc.update("DELETE FROM orders WHERE tenant_id = ?", otherTenant);
            jdbc.update("DELETE FROM stores WHERE tenant_id = ?", otherTenant);
            jdbc.update("DELETE FROM tenants WHERE id = ?", otherTenant);
        }
    }

    @Test
    void bostaReturnLocations_usesThisTenantsDecryptedKey_neverAnotherTenants() {
        UUID otherTenant = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name) VALUES (?, 'Cov Bosta Other')", otherTenant);
        UUID ownAccount = UUID.randomUUID(), otherAccount = UUID.randomUUID();
        jdbc.update("INSERT INTO courier_accounts (id, tenant_id, provider, api_key_encrypted, webhook_secret, status) " +
                    "VALUES (?, ?, 'bosta', ?, 'cov-hash-own', 'active')", ownAccount, tenantId, encryption.encrypt("cov-key-own"));
        jdbc.update("INSERT INTO courier_accounts (id, tenant_id, provider, api_key_encrypted, webhook_secret, status) " +
                    "VALUES (?, ?, 'bosta', ?, 'cov-hash-other', 'active')", otherAccount, otherTenant, encryption.encrypt("cov-key-other"));
        when(bostaV2.listPickupLocations(anyString())).thenAnswer(inv -> List.of(new BostaV2Client.PickupLocation(
            "loc-" + inv.getArgument(0), "Warehouse for " + inv.getArgument(0), true, "Cairo")));
        try {
            ResponseEntity<List> resp = get("/api/v1/tenant/bosta/return-locations", List.class);
            assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> list = resp.getBody();
            assertThat(list).extracting(l -> l.get("id")).containsExactly("loc-cov-key-own");
            verify(bostaV2).listPickupLocations("cov-key-own");
            verify(bostaV2, never()).listPickupLocations("cov-key-other");
        } finally {
            jdbc.update("DELETE FROM courier_accounts WHERE id IN (?, ?)", ownAccount, otherAccount);
            jdbc.update("DELETE FROM tenants WHERE id = ?", otherTenant);
        }
    }

    @Test
    void returnRequests_listAndDetail_crossTenantIsolated_withSameTenantPositiveControl() {
        UUID mine = seedReturnRequest(tenantId, storeId, "RR-CVG2A3");
        UUID otherTenant = UUID.randomUUID(), otherStore = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name) VALUES (?, 'Cov RR Other')", otherTenant);
        jdbc.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status) " +
                    "VALUES (?, ?, 'shopify', 'cov-rr-other.myshopify.com', 'disconnected')", otherStore, otherTenant);
        UUID theirs = seedReturnRequest(otherTenant, otherStore, "RR-CVG4B5");
        try {
            ResponseEntity<Map> list = get("/api/v1/return-requests", Map.class);
            assertThat(list.getStatusCode()).isEqualTo(HttpStatus.OK);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> items = (List<Map<String, Object>>) list.getBody().get("items");
            assertThat(items).as("same-tenant positive control").anyMatch(r -> "RR-CVG2A3".equals(r.get("reference")));
            assertThat(items).noneMatch(r -> "RR-CVG4B5".equals(r.get("reference")));

            ResponseEntity<Map> own = get("/api/v1/return-requests/" + mine, Map.class);
            assertThat(own.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(own.getBody().get("reference")).isEqualTo("RR-CVG2A3");
            assertThat(get("/api/v1/return-requests/" + theirs, Map.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        } finally {
            jdbc.update("DELETE FROM return_request_items WHERE tenant_id IN (?, ?)", tenantId, otherTenant);
            jdbc.update("DELETE FROM return_requests WHERE tenant_id IN (?, ?)", tenantId, otherTenant);
            jdbc.update("DELETE FROM orders WHERE tenant_id = ?", otherTenant);
            jdbc.update("DELETE FROM stores WHERE tenant_id = ?", otherTenant);
            jdbc.update("DELETE FROM tenants WHERE id = ?", otherTenant);
        }
    }

    @Test
    void portalSettings_returnsOwnTenantsSettings() {
        jdbc.update("UPDATE tenants SET portal_slug = 'cov-portal', portal_enabled = true WHERE id = ?", tenantId);
        try {
            ResponseEntity<Map> resp = get("/api/v1/tenant/portal-settings", Map.class);
            assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(resp.getBody()).containsEntry("slug", "cov-portal").containsEntry("enabled", true)
                .containsEntry("returnWindowDays", 30);
        } finally {
            jdbc.update("UPDATE tenants SET portal_slug = NULL, portal_enabled = false WHERE id = ?", tenantId);
        }
    }

    /**
     * P1 — GET / PUT / DELETE /tenant/portal-settings/logo: each reads or writes only the caller's
     * own tenant's logo. Another tenant with its own logo is never returned, replaced or removed;
     * positive controls on both sides.
     */
    @Test
    void portalSettingsLogo_crossTenantIsolated_getPutDelete_withSameTenantPositiveControl() throws Exception {
        UUID other = UUID.randomUUID(), otherOwner = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name) VALUES (?, 'Cov Logo Other')", other);
        jdbc.update("INSERT INTO users (id, tenant_id, name, email, password_hash, role, active) " +
                    "VALUES (?, ?, 'other', 'cov-logo-other@test.local', ?, 'owner'::user_role, true)",
                    otherOwner, other, passwordEncoder.encode("Password99!"));
        byte[] mine = covPng(java.awt.Color.RED), theirs = covPng(java.awt.Color.BLUE);
        UUID mineAsset = seedLogo(tenantId, mine), theirsAsset = seedLogo(other, theirs);
        try {
            String otherToken = rest.postForEntity(base() + "/api/v1/auth/login",
                Map.of("email", "cov-logo-other@test.local", "password", "Password99!"), TokenResponse.class)
                .getBody().accessToken();

            // GET: own logo (positive control); the other tenant gets its own, never mine.
            ResponseEntity<byte[]> own = get("/api/v1/tenant/portal-settings/logo", byte[].class);
            assertThat(own.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(own.getBody()).as("same-tenant positive control").isEqualTo(mine);
            assertThat(logoAs(otherToken).getBody()).isEqualTo(theirs);

            // PUT: replaces only my logo.
            org.springframework.util.LinkedMultiValueMap<String, Object> form = new org.springframework.util.LinkedMultiValueMap<>();
            HttpHeaders part = new HttpHeaders();
            part.setContentType(MediaType.IMAGE_PNG);
            form.add("file", new HttpEntity<>(new org.springframework.core.io.ByteArrayResource(covPng(java.awt.Color.GREEN)) {
                @Override public String getFilename() { return "cov.png"; }
            }, part));
            HttpHeaders h = new HttpHeaders();
            h.setBearerAuth(ownerToken);
            h.setContentType(MediaType.MULTIPART_FORM_DATA);
            assertThat(rest.exchange(base() + "/api/v1/tenant/portal-settings/logo", HttpMethod.PUT,
                new HttpEntity<>(form, h), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
            UUID replaced = jdbc.queryForObject("SELECT portal_logo_asset_id FROM tenants WHERE id = ?", UUID.class, tenantId);
            assertThat(replaced).isNotEqualTo(mineAsset);
            assertThat(jdbc.queryForObject("SELECT portal_logo_asset_id FROM tenants WHERE id = ?", UUID.class, other))
                .isEqualTo(theirsAsset);

            // DELETE: removes only my logo.
            HttpHeaders d = new HttpHeaders();
            d.setBearerAuth(ownerToken);
            assertThat(rest.exchange(base() + "/api/v1/tenant/portal-settings/logo", HttpMethod.DELETE,
                new HttpEntity<>(d), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(get("/api/v1/tenant/portal-settings/logo", byte[].class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM portal_assets WHERE tenant_id = ?", Integer.class, tenantId)).isZero();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM portal_assets WHERE tenant_id = ?", Integer.class, other)).isEqualTo(1);
            assertThat(logoAs(otherToken).getBody()).as("other tenant's logo untouched").isEqualTo(theirs);
        } finally {
            for (UUID t : List.of(tenantId, other)) {
                jdbc.update("UPDATE tenants SET portal_logo_asset_id = NULL WHERE id = ?", t);
                jdbc.update("DELETE FROM portal_assets WHERE tenant_id = ?", t);
            }
            jdbc.update("DELETE FROM refresh_tokens WHERE user_id = ?", otherOwner);
            jdbc.update("DELETE FROM users WHERE id = ?", otherOwner);
            jdbc.update("DELETE FROM tenants WHERE id = ?", other);
        }
    }

    private ResponseEntity<byte[]> logoAs(String token) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(token);
        return rest.exchange(base() + "/api/v1/tenant/portal-settings/logo", HttpMethod.GET, new HttpEntity<>(h), byte[].class);
    }

    private static byte[] covPng(java.awt.Color c) throws Exception {
        java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(8, 8, java.awt.image.BufferedImage.TYPE_INT_RGB);
        java.awt.Graphics2D g = img.createGraphics();
        g.setColor(c);
        g.fillRect(0, 0, 8, 8);
        g.dispose();
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    private UUID seedLogo(UUID tenant, byte[] png) throws Exception {
        String sha = HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(png));
        UUID asset = jdbc.queryForObject(
            "INSERT INTO portal_assets (tenant_id, kind, content_type, bytes, size_bytes, width, height, sha256) " +
            "VALUES (?, 'logo', 'image/png', ?, ?, 8, 8, ?) RETURNING id", UUID.class, tenant, png, png.length, sha);
        jdbc.update("UPDATE tenants SET portal_logo_asset_id = ? WHERE id = ?", asset, tenant);
        return asset;
    }

    @Test
    void variants_crossTenantIsolated_withSameTenantPositiveControl() {
        UUID otherTenant = UUID.randomUUID(), otherStore = UUID.randomUUID();
        UUID otherProduct = UUID.randomUUID(), otherVariant = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name) VALUES (?, 'Cov Variants Other')", otherTenant);
        jdbc.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status) " +
                    "VALUES (?, ?, 'shopify', 'cov-var-other.myshopify.com', 'disconnected')", otherStore, otherTenant);
        jdbc.update("INSERT INTO products (id, tenant_id, store_id, external_id, title, status) " +
                    "VALUES (?, ?, ?, 'P-CVG-O', 'Coverage Widget', 'active')", otherProduct, otherTenant, otherStore);
        jdbc.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku, non_returnable) " +
                    "VALUES (?, ?, ?, 'V-CVG-O', 'Other', 'CVG-OTHER', true)", otherVariant, otherTenant, otherProduct);
        try {
            ResponseEntity<Map> resp = get("/api/v1/variants?search=coverage", Map.class);
            assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> items = (List<Map<String, Object>>) resp.getBody().get("items");
            assertThat(items).as("same-tenant positive control").anyMatch(v -> variantId.toString().equals(v.get("id")));
            assertThat(items).noneMatch(v -> otherVariant.toString().equals(v.get("id")));
            assertThat(resp.getBody()).containsEntry("total", items.size());
        } finally {
            jdbc.update("DELETE FROM variants WHERE tenant_id = ?", otherTenant);
            jdbc.update("DELETE FROM products WHERE tenant_id = ?", otherTenant);
            jdbc.update("DELETE FROM stores WHERE tenant_id = ?", otherTenant);
            jdbc.update("DELETE FROM tenants WHERE id = ?", otherTenant);
        }
    }

    private UUID seedReturnRequest(UUID tenant, UUID store, String reference) {
        UUID order = jdbc.queryForObject(
            "INSERT INTO orders (tenant_id, store_id, external_id, number, status, payment_method, placed_at, on_hold) " +
            "VALUES (?, ?, ?, ?, 'delivered'::order_status, 'cod', now(), false) RETURNING id",
            UUID.class, tenant, store, "EXT-" + reference, "#" + reference);
        return jdbc.queryForObject(
            "INSERT INTO return_requests (tenant_id, order_id, reference) VALUES (?, ?, ?) RETURNING id",
            UUID.class, tenant, order, reference);
    }

    @Test
    void returnsPending_returnsSeededPiece() {
        String pieceId = UlidGenerator.generate();
        jdbc.update(
                "INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status) " +
                "VALUES (?, ?, ?, ?, 'P' || LPAD((abs(hashtext(?)) % 999999 + 1)::text, 6, '0'), " +
                "        'return_pending_inspection'::piece_status)",
                pieceId, tenantId, variantId, "PC-" + pieceId, pieceId);

        // {items, total} — not a bare list (FR-Overview §1.2: the Overview dashboard's
        // awaiting-inspection tile reads .total, never page .items.length). FR-24:
        // items is always [] now (listPending() retired with the old three-tab UI —
        // only countPending()/.total survives, since Overview depends on it); the old
        // items-non-empty assertion no longer applies.
        ResponseEntity<Map> resp = get("/api/v1/returns/pending", Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((Number) resp.getBody().get("total")).longValue()).isGreaterThanOrEqualTo(1);
    }

    @Test
    void inventoryStatusTotals_returnsSeededCount() {
        String pieceId = UlidGenerator.generate();
        jdbc.update(
                "INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status) " +
                "VALUES (?, ?, ?, ?, 'P' || LPAD((abs(hashtext(?)) % 999999 + 1)::text, 6, '0'), " +
                "        'available'::piece_status)",
                pieceId, tenantId, variantId, "PC-" + pieceId, pieceId);

        ResponseEntity<Map> resp = get("/api/v1/inventory/status-totals", Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        Map<String, Object> counts = (Map<String, Object>) resp.getBody().get("statusCounts");
        assertThat(((Number) counts.get("available")).longValue()).isGreaterThanOrEqualTo(1);
    }

    @Test
    void inventoryValuation_reflectsSeededCostedVariant() {
        jdbc.update("UPDATE variants SET unit_cost = 10.00 WHERE id = ?", variantId);
        String pieceId = UlidGenerator.generate();
        jdbc.update(
                "INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status) " +
                "VALUES (?, ?, ?, ?, 'P' || LPAD((abs(hashtext(?)) % 999999 + 1)::text, 6, '0'), " +
                "        'available'::piece_status)",
                pieceId, tenantId, variantId, "PC-" + pieceId, pieceId);

        ResponseEntity<Map> resp = get("/api/v1/inventory/valuation", Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((Number) resp.getBody().get("variantsCosted")).longValue()).isGreaterThanOrEqualTo(1);
        assertThat(new java.math.BigDecimal(resp.getBody().get("inventoryValue").toString()))
                .isEqualByComparingTo("10.00");

        jdbc.update("UPDATE variants SET unit_cost = NULL WHERE id = ?", variantId);
    }

    @Test
    void ordersFunnel_reflectsSeededOrderToday() {
        jdbc.update(
                "INSERT INTO orders (tenant_id, store_id, external_id, number, status, " +
                "    payment_method, placed_at, on_hold) " +
                "VALUES (?, ?, 'EXT-CVG-FUNNEL', '#CVG-FUNNEL', 'new'::order_status, " +
                "    'cod', now(), false)",
                tenantId, storeId);

        ResponseEntity<Map> resp = get("/api/v1/orders/funnel", Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((Number) resp.getBody().get("newCount")).intValue()).isGreaterThanOrEqualTo(1);
    }

    /** Orders tabs & filters (2026-10-30, approved): tab counts over the real RLS stack count only the caller's
     *  tenant — tenant B's order is never counted. attention=false: no alert check. */
    @Test
    void ordersCounts_countOwnTenantOnly() {
        jdbc.update(
            "INSERT INTO orders (tenant_id, store_id, external_id, number, status, " +
            "    payment_method, placed_at, on_hold) " +
            "VALUES (?, ?, 'EXT-CVG-COUNTS-A', '#CVG-COUNTS-A', 'new'::order_status, 'cod', now(), false)",
            tenantId, storeId);
        UUID otherTenant = UUID.randomUUID();
        UUID otherStore  = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name) VALUES (?, 'Cov Other')", otherTenant);
        jdbc.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status) " +
                    "VALUES (?, ?, 'shopify', 'cov-counts-other.myshopify.com', 'disconnected')", otherStore, otherTenant);
        jdbc.update("INSERT INTO orders (tenant_id, store_id, external_id, number, status, " +
                    "    payment_method, placed_at, on_hold) " +
                    "VALUES (?, ?, 'EXT-CVG-COUNTS-B', '#CVG-COUNTS-B', 'new'::order_status, 'cod', now(), false)",
                    otherTenant, otherStore);
        try {
            ResponseEntity<Map> resp = get("/api/v1/orders/counts?days=all&attention=false", Map.class);
            assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(((Number) resp.getBody().get("all")).intValue()).isEqualTo(1);
            assertThat(((Number) resp.getBody().get("toShip")).intValue()).isEqualTo(1);
        } finally {
            jdbc.update("DELETE FROM orders    WHERE tenant_id = ?", otherTenant);
            jdbc.update("DELETE FROM stores    WHERE tenant_id = ?", otherTenant);
            jdbc.update("DELETE FROM tenants   WHERE id = ?", otherTenant);
        }
    }

    @Test
    void ordersSummary_reflectsSeededOrders() {
        jdbc.update(
            "INSERT INTO orders (tenant_id, store_id, external_id, number, status, " +
            "    payment_method, placed_at, on_hold) " +
            "VALUES (?, ?, 'EXT-CVG-SUMMARY', '#CVG-SUMMARY', 'new'::order_status, " +
            "    'cod', now(), false)",
            tenantId, storeId);

        ResponseEntity<Map> resp = get("/api/v1/orders/summary", Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((Number) resp.getBody().get("total")).longValue()).isGreaterThanOrEqualTo(1);
        assertThat(((Number) resp.getBody().get("processing")).intValue()).isGreaterThanOrEqualTo(1);
    }

    @Test
    void inventoryThroughput_returnsNonEmptyArray() {
        // generate_series guarantees 30 data-points regardless of seeded events
        ResponseEntity<List> resp = get("/api/v1/inventory/throughput", List.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(resp.getBody()).isNotEmpty();
    }

    @Test
    void activityRecent_returnsSeededFinalizedReceipt() {
        UUID receiptId = UUID.randomUUID();
        jdbc.update(
                "INSERT INTO receipts (id, tenant_id, kind, status, reference, received_by, " +
                "    location_id, finalized_at) " +
                "VALUES (?, ?, 'inbound', 'finalized', 'REC-CVG-ACT', ?, ?, now())",
                receiptId, tenantId, ownerUserId, locationId);
        jdbc.update(
                "INSERT INTO receipt_lines (id, tenant_id, receipt_id, variant_id, quantity) " +
                "VALUES (gen_random_uuid(), ?, ?, ?, 5)",
                tenantId, receiptId, variantId);

        ResponseEntity<List> resp = get("/api/v1/activity/recent", List.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(resp.getBody()).isNotEmpty();

        jdbc.update("DELETE FROM receipt_lines WHERE receipt_id = ?", receiptId);
        jdbc.update("DELETE FROM receipts WHERE id = ?", receiptId);
    }

    @Test
    void returnsAnalytics_reflectsSeededNeverReceivedShipment() {
        UUID orderId      = UUID.randomUUID();
        UUID orderItemId  = UUID.randomUUID();
        UUID shipmentId   = UUID.randomUUID();
        String pieceId    = UlidGenerator.generate();

        jdbc.update("INSERT INTO orders (id, tenant_id, store_id, external_id, status, on_hold) " +
                    "VALUES (?, ?, ?, 'EXT-CVG-NR', 'new'::order_status, false)",
                    orderId, tenantId, storeId);
        jdbc.update("INSERT INTO order_items (id, tenant_id, order_id, variant_id, quantity) " +
                    "VALUES (?, ?, ?, ?, 1)", orderItemId, tenantId, orderId, variantId);
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status) " +
                    "VALUES (?, ?, ?, ?, 'P' || LPAD((abs(hashtext(?)) % 999999 + 1)::text, 6, '0'), " +
                    "        'available'::piece_status)",
                    pieceId, tenantId, variantId, "PC-" + pieceId, pieceId);
        jdbc.update("INSERT INTO allocations (id, tenant_id, order_item_id, piece_id, status) " +
                    "VALUES (gen_random_uuid(), ?, ?, ?, 'packed'::allocation_status)",
                    tenantId, orderItemId, pieceId);
        jdbc.update("INSERT INTO shipments " +
                    "(id, tenant_id, order_id, tracking_number, internal_state, shipment_leg, returned_at) " +
                    "VALUES (?, ?, ?, 'TN-NEVER-REC', 'returned'::shipment_internal_state, 'forward', " +
                    "        now() - interval '1 hour')",
                    shipmentId, tenantId, orderId);
        // never_received_window_days default is 3 — set to 0 so this seeded shipment
        // (returned 1 hour ago) counts as "expected but not scanned" immediately.
        jdbc.update("UPDATE tenants SET never_received_window_days = 0 WHERE id = ?", tenantId);

        // FR-24: /returns/never-received (raw HTTP endpoint) was retired with the old
        // three-tab UI — neverReceived() is now wrapped, unmodified, inside analytics'
        // expectedNotScannedCount.
        ResponseEntity<Map> resp = get("/api/v1/returns/analytics", Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((Number) resp.getBody().get("expectedNotScannedCount")).intValue())
            .isGreaterThanOrEqualTo(1);

        jdbc.update("UPDATE tenants SET never_received_window_days = 3 WHERE id = ?", tenantId);
    }

    @Test
    void returnsSessions_returnsSeededSession() {
        UUID sessionId = UUID.randomUUID();
        jdbc.update("INSERT INTO return_sessions (id, tenant_id, status, opened_by) " +
                    "VALUES (?, ?, 'open', ?)",
                    sessionId, tenantId, ownerUserId);

        // {items, total} — not a bare list (same convention as /returns/pending).
        ResponseEntity<Map> resp = get("/api/v1/returns/sessions", Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        List<?> items = (List<?>) resp.getBody().get("items");
        assertThat(items).isNotEmpty();
        assertThat(((Number) resp.getBody().get("total")).longValue()).isGreaterThanOrEqualTo(1);

        jdbc.update("DELETE FROM return_sessions WHERE id = ?", sessionId);
    }

    @Test
    void returnsSessionDetail_returnsSeededSessionWithItems() {
        UUID sessionId = UUID.randomUUID();
        String pieceId = UlidGenerator.generate();
        jdbc.update("INSERT INTO return_sessions (id, tenant_id, status, opened_by) " +
                    "VALUES (?, ?, 'open', ?)",
                    sessionId, tenantId, ownerUserId);
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status) " +
                    "VALUES (?, ?, ?, ?, 'P' || LPAD((abs(hashtext(?)) % 999999 + 1)::text, 6, '0'), " +
                    "        'return_pending_inspection'::piece_status)",
                    pieceId, tenantId, variantId, "PC-" + pieceId, pieceId);
        jdbc.update("INSERT INTO return_session_items " +
                    "(id, tenant_id, session_id, piece_id, scanned_by, scan_source) " +
                    "VALUES (gen_random_uuid(), ?, ?, ?, ?, 'barcode')",
                    tenantId, sessionId, pieceId, ownerUserId);

        ResponseEntity<Map> resp = get("/api/v1/returns/sessions/" + sessionId, Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(resp.getBody().get("status")).isEqualTo("open");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) resp.getBody().get("items");
        assertThat(items).hasSize(1);
        assertThat(items.get(0).get("piece_id")).isEqualTo(pieceId);

        jdbc.update("DELETE FROM return_session_items WHERE session_id = ?", sessionId);
        jdbc.update("DELETE FROM return_sessions WHERE id = ?", sessionId);
        jdbc.update("DELETE FROM pieces WHERE id = ?", pieceId);
    }

    @Test
    void ordersDailyCounts_returnsNonEmptyArray() {
        // generate_series guarantees at least 30 data-points regardless of seeded orders
        ResponseEntity<List> resp = get("/api/v1/orders/daily-counts", List.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(resp.getBody()).isNotEmpty();
    }

    @Test
    void lookup_returnsSeededPiece() {
        String pieceId = UlidGenerator.generate();
        jdbc.update(
                "INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status) " +
                "VALUES (?, ?, ?, ?, 'P' || LPAD((abs(hashtext(?)) % 999999 + 1)::text, 6, '0'), " +
                "        'available'::piece_status)",
                pieceId, tenantId, variantId, "PC-" + pieceId, pieceId);

        ResponseEntity<Map> resp = get("/api/v1/lookup?q=PC-" + pieceId, Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(resp.getBody().get("type")).isEqualTo("piece");
    }

    @Test
    void fulfillPrintBatchOptions_readsOwnTenantsPaper_neverAnotherTenants() {
        // Pick & Pack S2: the print dialog's default paper comes from THIS tenant's Bosta
        // awb_format. The other tenant has A6 too, so once our own account is gone the answer
        // must fall back to A4 — proving the other tenant's row is never read.
        UUID otherTenant = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name) VALUES (?, 'Cov Print Other')", otherTenant);
        UUID ownAccount = UUID.randomUUID(), otherAccount = UUID.randomUUID();
        jdbc.update("INSERT INTO courier_accounts (id, tenant_id, provider, api_key_encrypted, webhook_secret, status, awb_format) " +
                    "VALUES (?, ?, 'bosta', ?, 'cov-print-own', 'active', 'A6')", ownAccount, tenantId, encryption.encrypt("cov-print-own"));
        jdbc.update("INSERT INTO courier_accounts (id, tenant_id, provider, api_key_encrypted, webhook_secret, status, awb_format) " +
                    "VALUES (?, ?, 'bosta', ?, 'cov-print-other', 'active', 'A6')", otherAccount, otherTenant, encryption.encrypt("cov-print-other"));
        try {
            ResponseEntity<Map> own = get("/api/v1/fulfill/print-batches/options", Map.class);
            assertThat(own.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(own.getBody().get("defaultPaper")).isEqualTo("A6");

            jdbc.update("DELETE FROM courier_accounts WHERE id = ?", ownAccount);
            ResponseEntity<Map> none = get("/api/v1/fulfill/print-batches/options", Map.class);
            assertThat(none.getBody().get("defaultPaper")).isEqualTo("A4");
        } finally {
            jdbc.update("DELETE FROM courier_accounts WHERE id IN (?, ?)", ownAccount, otherAccount);
            jdbc.update("DELETE FROM tenants WHERE id = ?", otherTenant);
        }
    }

    @Test
    void fulfillMode_returnsOwnTenantsMode() {
        // Pick & Pack S3: the store's packing mode, readable by every role.
        jdbc.update("UPDATE tenants SET pick_pack_mode = 'waybill_scan' WHERE id = ?", tenantId);
        try {
            ResponseEntity<Map> resp = get("/api/v1/fulfill/mode", Map.class);
            assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(resp.getBody().get("mode")).isEqualTo("waybill_scan");
        } finally {
            jdbc.update("UPDATE tenants SET pick_pack_mode = 'order_queue' WHERE id = ?", tenantId);
        }
    }

    @Test
    void printJobs_returnOwnTenantsJob() {
        // Merged-PDF slice B: the tenant's latest print job, its progress and its PDF — this tenant's own row.
        UUID jobId = jdbc.queryForObject(
            "INSERT INTO pack_print_jobs (tenant_id, requested_by, kind, scope, sort, paper, status, total, done_count, " +
            "                             result, pdf, pdf_bytes, finished_at, expires_at) " +
            "VALUES (?, ?, 'print', 'all', 'oldest', 'A6', 'done', 0, 0, '{\"items\":[],\"message\":null}'::jsonb, " +
            "        '%PDF-cov'::bytea, 8, now(), now() + interval '24 hours') RETURNING id",
            UUID.class, tenantId, ownerUserId);
        try {
            ResponseEntity<Map> latest = get("/api/v1/fulfill/print-jobs/latest", Map.class);
            assertThat(latest.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(latest.getBody().get("jobId")).isEqualTo(jobId.toString());
            ResponseEntity<Map> one = get("/api/v1/fulfill/print-jobs/" + jobId, Map.class);
            assertThat(one.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(one.getBody().get("status")).isEqualTo("done");
            ResponseEntity<byte[]> pdf = get("/api/v1/fulfill/print-jobs/" + jobId + "/pdf", byte[].class);
            assertThat(pdf.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(new String(pdf.getBody())).isEqualTo("%PDF-cov");
        } finally {
            jdbc.update("DELETE FROM pack_print_jobs WHERE id = ?", jobId);
        }
    }

    @Test
    void packListsAndSessionSummary_returnOwnTenantsData() {
        // Pick & Pack S4: today's print batches, printed-but-not-packed, a session summary — this
        // tenant's own rows.
        UUID orderId = UUID.randomUUID();
        jdbc.update("INSERT INTO orders (id, tenant_id, store_id, external_id, number, status, on_hold, placed_at) " +
                    "VALUES (?, ?, ?, 'EXT-CVG-PACKLIST', '#CVG-PL', 'new'::order_status, false, now())",
                    orderId, tenantId, storeId);
        UUID shipmentId = jdbc.queryForObject(
            "INSERT INTO shipments (tenant_id, order_id, provider, tracking_number, internal_state, shipment_leg) " +
            "VALUES (?, ?, 'bosta', 'TN-CVG-PACKLIST', 'created'::shipment_internal_state, 'forward') RETURNING id",
            UUID.class, tenantId, orderId);
        UUID batchId = jdbc.queryForObject(
            "INSERT INTO pack_print_batches (tenant_id, batch_no, printed_by, paper, sort, scope, waybill_count, order_guaranteed) " +
            "VALUES (?, 1, ?, 'A6', 'oldest', 'new', 1, true) RETURNING id", UUID.class, tenantId, ownerUserId);
        jdbc.update("INSERT INTO pack_print_batch_items (batch_id, tenant_id, order_id, shipment_id, tracking_number, position) " +
                    "VALUES (?, ?, ?, ?, 'TN-CVG-PACKLIST', 1)", batchId, tenantId, orderId, shipmentId);
        UUID sessionId = jdbc.queryForObject(
            "INSERT INTO pack_sessions (tenant_id, user_id, mode) VALUES (?, ?, 'waybill_scan') RETURNING id",
            UUID.class, tenantId, ownerUserId);
        try {
            ResponseEntity<List> today = get("/api/v1/fulfill/print-batches/today", List.class);
            assertThat(today.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(today.getBody()).hasSize(1);
            ResponseEntity<List> notPacked = get("/api/v1/fulfill/printed-not-packed", List.class);
            assertThat(notPacked.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(notPacked.getBody()).extracting(r -> ((Map<?, ?>) r).get("trackingNumber")).containsExactly("TN-CVG-PACKLIST");
            ResponseEntity<Map> summary = get("/api/v1/pack-sessions/" + sessionId + "/summary", Map.class);
            assertThat(summary.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(summary.getBody().get("sessionId")).isEqualTo(sessionId.toString());
        } finally {
            jdbc.update("DELETE FROM pack_sessions WHERE id = ?", sessionId);
            jdbc.update("DELETE FROM pack_print_batch_items WHERE batch_id = ?", batchId);
            jdbc.update("DELETE FROM pack_print_batches WHERE id = ?", batchId);
        }
    }

    @Test
    void phoneScannerPairing_returnsOwnPairing() throws Exception {
        // Q1: the tablet's view of its own phone pairing (this tablet, this worker), and the
        // phone's own status (device secret → this tenant's pairing via hatch #15, with the
        // scanning screen open on the tablet) — this tenant's rows.
        String deviceId = "cvgTablet" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String deviceSecret = "cvg-device-secret-" + UUID.randomUUID();
        java.security.MessageDigest sha = java.security.MessageDigest.getInstance("SHA-256");
        String secretHash = java.util.HexFormat.of().formatHex(sha.digest(deviceSecret.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        UUID pairingId = jdbc.queryForObject(
            "INSERT INTO scan_pairings (tenant_id, station_device_id, station_user_id, pair_code_hash, device_secret_hash, " +
            "                           pair_code_expires_at, claimed_at, expires_at, device_label, active_target) " +
            "VALUES (?, ?, ?, ?, ?, now() + interval '2 minutes', now(), now() + interval '12 hours', 'iPhone · Safari', " +
            "        'Pick & Pack · #CVG') RETURNING id",
            UUID.class, tenantId, deviceId, ownerUserId, "cvg-pair-" + UUID.randomUUID(), secretHash);
        try {
            ResponseEntity<Map> current = get("/api/v1/station/pairings/current?deviceId=" + deviceId, Map.class);
            assertThat(current.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(current.getBody().get("status")).isEqualTo("connected");
            assertThat(current.getBody().get("pairingId")).isEqualTo(pairingId.toString());

            HttpHeaders phone = new HttpHeaders();
            phone.set("X-Device-Secret", deviceSecret);
            ResponseEntity<Map> status = rest.exchange(base() + "/api/v1/scan-pair/status", HttpMethod.GET,
                new HttpEntity<>(phone), Map.class);
            assertThat(status.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(status.getBody().get("state")).isEqualTo("connected");
            assertThat(status.getBody().get("workerName")).isEqualTo(
                jdbc.queryForObject("SELECT name FROM users WHERE id = ?", String.class, ownerUserId));
            assertThat(status.getBody().get("target")).isEqualTo("Pick & Pack · #CVG");
        } finally {
            jdbc.update("DELETE FROM scan_pairings WHERE id = ?", pairingId);
        }
    }

    @Test
    void packSessionAndSummary_returnOwnSession() {
        // Pick & Pack S3: a pack session (and the page summary naming it) — the caller's own,
        // in this tenant.
        UUID sessionId = jdbc.queryForObject(
            "INSERT INTO pack_sessions (tenant_id, user_id, mode) VALUES (?, ?, 'waybill_scan') RETURNING id",
            UUID.class, tenantId, ownerUserId);
        try {
            ResponseEntity<Map> session = get("/api/v1/pack-sessions/" + sessionId, Map.class);
            assertThat(session.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(session.getBody().get("id")).isEqualTo(sessionId.toString());
            assertThat(session.getBody().get("status")).isEqualTo("open");

            ResponseEntity<Map> summary = get("/api/v1/pack-sessions/summary", Map.class);
            assertThat(summary.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(summary.getBody().get("openSessionId")).isEqualTo(sessionId.toString());
        } finally {
            jdbc.update("DELETE FROM pack_sessions WHERE id = ?", sessionId);
        }
    }

    @Test
    void fulfillGather_returnsSeededDemand() {
        UUID orderId     = UUID.randomUUID();
        UUID orderItemId = UUID.randomUUID();
        jdbc.update("INSERT INTO orders (id, tenant_id, store_id, external_id, number, status, on_hold, placed_at) " +
                    "VALUES (?, ?, ?, 'EXT-CVG-GATHER', '#CVG-GATHER', 'ready_to_pick'::order_status, false, now())",
                    orderId, tenantId, storeId);
        jdbc.update("INSERT INTO order_items (id, tenant_id, order_id, variant_id, quantity) " +
                    "VALUES (?, ?, ?, ?, 3)", orderItemId, tenantId, orderId, variantId);
        // PICKABLE_ORDERS_FILTER (2026-07-28): non-self-pickup orders now require a
        // forward shipment in 'created' state to be gatherable/queueable at all.
        jdbc.update("INSERT INTO shipments (tenant_id, order_id, provider, internal_state, shipment_leg) " +
                    "VALUES (?, ?, 'bosta', 'created'::shipment_internal_state, 'forward')",
                    tenantId, orderId);

        ResponseEntity<Map> resp = get("/api/v1/fulfill/gather", Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) resp.getBody().get("rows");
        assertThat(rows).isNotEmpty();
    }

    @Test
    void catalog_committedAndAvailable_reflectSeededOrder() {
        // Positive control: PHASE 0 narrowed committed to orders.status='new'; the
        // committed-over-counting fix additionally requires the SAME pickable
        // shipment-gate the Fulfill queue uses (FulfillService.PICKABLE_SHIPMENT_GATE) —
        // self-pickup, or the latest forward shipment at internal_state='created'. This
        // order clears the gate via a 'created' forward shipment. A piece at the
        // (is_fulfillment=true) location contributes to on_hand.
        UUID orderId     = UUID.randomUUID();
        UUID orderItemId = UUID.randomUUID();
        String pieceId   = UlidGenerator.generate();

        jdbc.update("INSERT INTO orders (id, tenant_id, store_id, external_id, status, on_hold) " +
                    "VALUES (?, ?, ?, 'EXT-CVG-CATALOG', 'new'::order_status, false)",
                    orderId, tenantId, storeId);
        jdbc.update("INSERT INTO shipments (tenant_id, order_id, provider, tracking_number, internal_state, shipment_leg) " +
                    "VALUES (?, ?, 'bosta', 'TN-CVG-CATALOG', 'created'::shipment_internal_state, 'forward')",
                    tenantId, orderId);
        jdbc.update("INSERT INTO order_items (id, tenant_id, order_id, variant_id, quantity) " +
                    "VALUES (?, ?, ?, ?, 2)", orderItemId, tenantId, orderId, variantId);
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_location_id) " +
                    "VALUES (?, ?, ?, ?, 'P' || LPAD((abs(hashtext(?)) % 999999 + 1)::text, 6, '0'), " +
                    "        'available'::piece_status, ?)",
                    pieceId, tenantId, variantId, "PC-" + pieceId, pieceId, locationId);

        ResponseEntity<Map> resp = get("/api/v1/catalog", Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> products = (List<Map<String, Object>>) resp.getBody().get("products");
        Map<String, Object> variant = products.stream()
            .flatMap(p -> ((List<Map<String, Object>>) p.get("variants")).stream())
            .filter(v -> variantId.toString().equals(v.get("id")))
            .findFirst()
            .orElseThrow(() -> new AssertionError("seeded variant not found in catalog response"));

        assertThat(((Number) variant.get("committed")).longValue())
            .as("committed must reflect the seeded in-window order")
            .isEqualTo(2L);
        assertThat(((Number) variant.get("available")).longValue())
            .as("available = on_hand(1) - committed(2)")
            .isEqualTo(-1L);

        // PHASE 0: a piece already scanned/allocated (allocation status='active') to a
        // second 'new' order's line must net that line's contribution to zero — proves
        // VariantStockService's allocation-netting under the real HTTP/RLS path, not just
        // an in-process unit test. Total committed stays 2 (order1's un-allocated line
        // only) — order2's fully-covered line adds nothing.
        UUID order2Id     = UUID.randomUUID();
        UUID order2ItemId = UUID.randomUUID();
        String piece2Id   = UlidGenerator.generate();
        jdbc.update("INSERT INTO orders (id, tenant_id, store_id, external_id, status, on_hold) " +
                    "VALUES (?, ?, ?, 'EXT-CVG-CATALOG-SCANNED', 'new'::order_status, false)",
                    order2Id, tenantId, storeId);
        jdbc.update("INSERT INTO order_items (id, tenant_id, order_id, variant_id, quantity) " +
                    "VALUES (?, ?, ?, ?, 1)", order2ItemId, tenantId, order2Id, variantId);
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_location_id) " +
                    "VALUES (?, ?, ?, ?, 'P' || LPAD((abs(hashtext(?)) % 999999 + 1)::text, 6, '0'), " +
                    "        'reserved'::piece_status, ?)",
                    piece2Id, tenantId, variantId, "PC-" + piece2Id, piece2Id, locationId);
        jdbc.update("INSERT INTO allocations (id, tenant_id, order_item_id, piece_id, status) " +
                    "VALUES (gen_random_uuid(), ?, ?, ?, 'active'::allocation_status)",
                    tenantId, order2ItemId, piece2Id);
        try {
            ResponseEntity<Map> scannedResp = get("/api/v1/catalog", Map.class);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> scannedProducts =
                (List<Map<String, Object>>) scannedResp.getBody().get("products");
            Map<String, Object> scannedVariant = scannedProducts.stream()
                .flatMap(p -> ((List<Map<String, Object>>) p.get("variants")).stream())
                .filter(v -> variantId.toString().equals(v.get("id")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("seeded variant not found in catalog response"));
            assertThat(((Number) scannedVariant.get("committed")).longValue())
                .as("order2's active allocation must net its line to 0; total committed unchanged at 2")
                .isEqualTo(2L);
        } finally {
            jdbc.update("DELETE FROM allocations WHERE order_item_id = ?", order2ItemId);
            jdbc.update("DELETE FROM pieces WHERE id = ?", piece2Id);
            jdbc.update("DELETE FROM order_items WHERE id = ?", order2ItemId);
            jdbc.update("DELETE FROM orders WHERE id = ?", order2Id);
        }

        // imageUrl null case: the shared P-CVG fixture (productId) never sets image_url —
        // must surface as JSON null, not an empty string or a missing key.
        Map<String, Object> productRow = products.stream()
            .filter(p -> productId.toString().equals(p.get("id")))
            .findFirst()
            .orElseThrow(() -> new AssertionError("seeded product not found in catalog response"));
        assertThat(productRow.containsKey("imageUrl"))
            .as("imageUrl key must be present in the product row")
            .isTrue();
        assertThat(productRow.get("imageUrl"))
            .as("product with no Shopify image must surface imageUrl=null")
            .isNull();

        // imageUrl non-null case: a separate product with image_url set must round-trip verbatim.
        UUID imgProductId = UUID.randomUUID();
        String expectedImageUrl = "https://cdn.shopify.com/s/files/1/0000/0001/products/cvg-image.jpg";
        jdbc.update("INSERT INTO products (id, tenant_id, store_id, external_id, title, status, image_url) " +
                    "VALUES (?, ?, ?, 'P-CVG-IMG', 'Coverage Widget With Image', 'active', ?)",
                    imgProductId, tenantId, storeId, expectedImageUrl);
        try {
            ResponseEntity<Map> imgResp = get("/api/v1/catalog", Map.class);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> imgProducts = (List<Map<String, Object>>) imgResp.getBody().get("products");
            Map<String, Object> imgProductRow = imgProducts.stream()
                .filter(p -> imgProductId.toString().equals(p.get("id")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("image-seeded product not found in catalog response"));
            assertThat(imgProductRow.get("imageUrl"))
                .as("product with a Shopify image must round-trip the exact CDN URL")
                .isEqualTo(expectedImageUrl);
        } finally {
            jdbc.update("DELETE FROM products WHERE id = ?", imgProductId);
        }
    }

    @Test
    void catalog_committed_excludesNewOrderWhoseForwardShipmentAlreadyDelivered() {
        // The committed-over-counting fix, under real RLS/HTTP: an order stuck at
        // orders.status='new' whose forward shipment already progressed past 'created'
        // (here: 'delivered') is not open backlog — Traced's own pack flow never ran for
        // it, but the shipment shows it's already out the door. Proven on live pilot data
        // (The Snouts, 2026-08): 40 of 45 units counted for one variant were exactly this
        // shape. Must contribute 0, not its order_item quantity.
        UUID deliveredOrderId     = UUID.randomUUID();
        UUID deliveredOrderItemId = UUID.randomUUID();
        jdbc.update("INSERT INTO orders (id, tenant_id, store_id, external_id, status, on_hold) " +
                    "VALUES (?, ?, ?, 'EXT-CVG-DELIVERED-STUCK', 'new'::order_status, false)",
                    deliveredOrderId, tenantId, storeId);
        jdbc.update("INSERT INTO shipments (tenant_id, order_id, provider, tracking_number, internal_state, shipment_leg) " +
                    "VALUES (?, ?, 'bosta', 'TN-CVG-DELIVERED-STUCK', 'delivered'::shipment_internal_state, 'forward')",
                    tenantId, deliveredOrderId);
        jdbc.update("INSERT INTO order_items (id, tenant_id, order_id, variant_id, quantity) " +
                    "VALUES (?, ?, ?, ?, 40)", deliveredOrderItemId, tenantId, deliveredOrderId, variantId);

        try {
            ResponseEntity<Map> resp = get("/api/v1/catalog", Map.class);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> products = (List<Map<String, Object>>) resp.getBody().get("products");
            Map<String, Object> variant = products.stream()
                .flatMap(p -> ((List<Map<String, Object>>) p.get("variants")).stream())
                .filter(v -> variantId.toString().equals(v.get("id")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("seeded variant not found in catalog response"));
            assertThat(((Number) variant.get("committed")).longValue())
                .as("a 'new' order whose forward shipment already shows 'delivered' must not contribute — " +
                    "it isn't sitting pre-shipment, regardless of orders.status")
                .isEqualTo(0L);
        } finally {
            jdbc.update("DELETE FROM order_items WHERE id = ?", deliveredOrderItemId);
            jdbc.update("DELETE FROM shipments WHERE order_id = ?", deliveredOrderId);
            jdbc.update("DELETE FROM orders WHERE id = ?", deliveredOrderId);
        }
    }

    @Test
    void shopifyInventoryReconcile_returnsComputedReportForSeededVariant() {
        // Reuse the shared is_fulfillment=true fixture location (V61: one per tenant) —
        // link it to Shopify for the duration of this test, then unlink it again.
        jdbc.update(
            "UPDATE locations SET shopify_location_id = 'gid://shopify/Location/cvg-traced', " +
            "    shopify_sync_status = 'linked' WHERE id = ?",
            locationId);
        // The shared fixture store is deliberately status='disconnected' (see seedFixtures) —
        // StoreRepository.findActiveStoreByTenant() correctly excludes it, so this endpoint
        // needs it flipped to 'connected' for its own duration, same in/out pattern as the
        // location above.
        jdbc.update("UPDATE stores SET status = 'connected' WHERE id = ?", storeId);

        when(tokenProvider.getValidToken(any())).thenReturn("test-token");
        when(shopifyGateway.resolveInventoryItemId(any(), any(), any()))
            .thenReturn("gid://shopify/InventoryItem/cvg");
        when(shopifyGateway.fetchAvailableQuantities(any(), any(), any(), any()))
            .thenReturn(List.of());

        try {
            ResponseEntity<Map> resp = get("/api/v1/shopify/inventory/reconcile", Map.class);
            assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);

            @SuppressWarnings("unchecked")
            List<Map<String, Object>> rows = (List<Map<String, Object>>) resp.getBody().get("rows");
            assertThat(rows).isNotEmpty();
            assertThat(rows).anyMatch(r -> variantId.toString().equals(r.get("variantId")));
        } finally {
            jdbc.update(
                "UPDATE locations SET shopify_location_id = NULL, shopify_sync_status = 'unsynced' " +
                "WHERE id = ?",
                locationId);
            jdbc.update("UPDATE stores SET status = 'disconnected' WHERE id = ?", storeId);
        }
    }

    @Test
    void locationsShopifyJunkReport_returnsSeededNonFulfillmentLinkedLocation() {
        UUID junkId = UUID.randomUUID();
        jdbc.update(
            "INSERT INTO locations (id, tenant_id, name, type, is_default, is_fulfillment, " +
            "    shopify_location_id, shopify_sync_status) " +
            "VALUES (?, ?, 'CVG Junk Showroom', 'warehouse', false, false, " +
            "    'gid://shopify/Location/junk-cvg', 'linked')",
            junkId, tenantId);

        ResponseEntity<List> resp = get("/api/v1/locations/shopify-junk-report", List.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(resp.getBody()).isNotEmpty();

        jdbc.update("DELETE FROM locations WHERE id = ?", junkId);
    }

    @Test
    void stockTakeReconciliation_returnsComputedReportForSeededSession() {
        UUID sessionId = UUID.randomUUID();
        String pieceId = UlidGenerator.generate();

        jdbc.update(
            "INSERT INTO stock_take_sessions (id, tenant_id, status, scope_type, location_id, opened_by) " +
            "VALUES (?, ?, 'open', 'all', ?, ?)",
            sessionId, tenantId, locationId, ownerUserId);
        jdbc.update(
            "INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_location_id) " +
            "VALUES (?, ?, ?, ?, 'P' || LPAD((abs(hashtext(?)) % 999999 + 1)::text, 6, '0'), " +
            "        'available'::piece_status, ?)",
            pieceId, tenantId, variantId, "PC-" + pieceId, pieceId, locationId);
        jdbc.update(
            "INSERT INTO stock_take_expected (tenant_id, session_id, piece_id, variant_id, status_at_open) " +
            "VALUES (?, ?, ?, ?, 'available')",
            tenantId, sessionId, pieceId, variantId);

        ResponseEntity<Map> resp = get(
            "/api/v1/stock-takes/sessions/" + sessionId + "/reconciliation", Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rollup = (List<Map<String, Object>>) resp.getBody().get("variantRollup");
        assertThat(rollup).anyMatch(r -> variantId.toString().equals(r.get("variantId")));

        @SuppressWarnings("unchecked")
        Map<String, Object> buckets = (Map<String, Object>) resp.getBody().get("buckets");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> uncounted = (List<Map<String, Object>>) buckets.get("on_shelf_uncounted");
        assertThat(uncounted).anyMatch(p -> pieceId.equals(p.get("pieceId")));

        jdbc.update("DELETE FROM stock_take_expected WHERE session_id = ?", sessionId);
        jdbc.update("DELETE FROM stock_take_sessions WHERE id = ?", sessionId);
        jdbc.update("DELETE FROM pieces WHERE id = ?", pieceId);
    }

    @Test
    void stockTakeSummary_reflectsSeededSession() {
        UUID sessionId = UUID.randomUUID();
        jdbc.update(
            "INSERT INTO stock_take_sessions (id, tenant_id, status, scope_type, location_id, opened_by) " +
            "VALUES (?, ?, 'open', 'all', ?, ?)",
            sessionId, tenantId, locationId, ownerUserId);

        ResponseEntity<Map> resp = get("/api/v1/stock-takes/summary", Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((Number) resp.getBody().get("openSessions")).longValue()).isGreaterThanOrEqualTo(1);
        assertThat(((Number) resp.getBody().get("countsThisMonth")).longValue()).isGreaterThanOrEqualTo(1);

        jdbc.update("DELETE FROM stock_take_sessions WHERE id = ?", sessionId);
    }

    @Test
    void stockTakeSessionsList_returnsSeededSession() {
        UUID sessionId = UUID.randomUUID();
        jdbc.update(
            "INSERT INTO stock_take_sessions (id, tenant_id, status, scope_type, location_id, opened_by) " +
            "VALUES (?, ?, 'open', 'all', ?, ?)",
            sessionId, tenantId, locationId, ownerUserId);

        ResponseEntity<List> resp = get("/api/v1/stock-takes/sessions", List.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> body = resp.getBody();
        assertThat(body).anyMatch(r -> sessionId.toString().equals(r.get("sessionId")));

        jdbc.update("DELETE FROM stock_take_sessions WHERE id = ?", sessionId);
    }

    @Test
    void stockTakeSessionDetail_returnsSeededSessionWithSyncStatus() {
        UUID sessionId = UUID.randomUUID();
        jdbc.update(
            "INSERT INTO stock_take_sessions (id, tenant_id, status, scope_type, location_id, opened_by) " +
            "VALUES (?, ?, 'finalized', 'all', ?, ?)",
            sessionId, tenantId, locationId, ownerUserId);
        jdbc.update(
            "INSERT INTO stock_take_shopify_syncs (id, tenant_id, session_id, status, payload) " +
            "VALUES (gen_random_uuid(), ?, ?, 'pushed', " +
            "        ('{\"locationId\":\"' || ? || '\",\"deltas\":{\"' || ? || '\":2}}')::jsonb)",
            tenantId, sessionId, locationId, variantId);

        ResponseEntity<Map> resp = get(
            "/api/v1/stock-takes/sessions/" + sessionId, Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(resp.getBody().get("sessionId")).isEqualTo(sessionId.toString());

        @SuppressWarnings("unchecked")
        Map<String, Object> shopifySync = (Map<String, Object>) resp.getBody().get("shopifySync");
        assertThat(shopifySync).isNotNull();
        assertThat(shopifySync.get("status")).isEqualTo("pushed");
        assertThat(shopifySync.get("referenceDocumentUri")).isEqualTo("traced://stock-take/" + sessionId);

        jdbc.update("DELETE FROM stock_take_shopify_syncs WHERE session_id = ?", sessionId);
        jdbc.update("DELETE FROM stock_take_sessions WHERE id = ?", sessionId);
    }

    @Test
    void overviewTrends_reflectsSeededOrderToday() {
        jdbc.update(
                "INSERT INTO orders (tenant_id, store_id, external_id, number, status, " +
                "    payment_method, placed_at, on_hold) " +
                "VALUES (?, ?, 'EXT-CVG-OVTRENDS', '#CVG-OVTRENDS', 'new'::order_status, " +
                "    'cod', now(), false)",
                tenantId, storeId);

        ResponseEntity<List> resp = get("/api/v1/overview/trends", List.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> body = resp.getBody();
        Map<String, Object> orders = body.stream()
            .filter(m -> "orders".equals(m.get("metric")))
            .findFirst().orElseThrow(() -> new AssertionError("orders metric not found"));
        assertThat(((Number) orders.get("total")).intValue()).isGreaterThanOrEqualTo(1);
    }

    @Test
    void overviewLateToPack_reflectsSeededPrePackOrder() {
        jdbc.update(
                "INSERT INTO orders (tenant_id, store_id, external_id, number, status, " +
                "    payment_method, placed_at, on_hold) " +
                "VALUES (?, ?, 'EXT-CVG-LATETOPACK', '#CVG-LATETOPACK', 'new'::order_status, " +
                "    'cod', now() - interval '30 hours', false)",
                tenantId, storeId);

        ResponseEntity<Map> resp = get("/api/v1/overview/late-to-pack", Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((Number) resp.getBody().get("overdue")).intValue()).isGreaterThanOrEqualTo(1);
    }

    @Test
    void overviewTopSkus_reflectsSeededOrderItem() {
        UUID orderId = UUID.randomUUID();
        jdbc.update(
                "INSERT INTO orders (id, tenant_id, store_id, external_id, number, status, " +
                "    payment_method, placed_at, on_hold) " +
                "VALUES (?, ?, ?, 'EXT-CVG-OVSKUS', '#CVG-OVSKUS', 'new'::order_status, " +
                "    'cod', now(), false)",
                orderId, tenantId, storeId);
        jdbc.update(
                "INSERT INTO order_items (id, tenant_id, order_id, variant_id, quantity) " +
                "VALUES (gen_random_uuid(), ?, ?, ?, 3)",
                tenantId, orderId, variantId);

        ResponseEntity<List> resp = get("/api/v1/overview/top-skus", List.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(resp.getBody()).isNotEmpty();

        jdbc.update("DELETE FROM order_items WHERE order_id = ?", orderId);
        jdbc.update("DELETE FROM orders WHERE id = ?", orderId);
    }

    @Test
    void analyticsSalesCities_reflectSeededDeliveredOrder() {
        UUID orderId = UUID.randomUUID();
        UUID shipmentId = UUID.randomUUID();
        jdbc.update(
                "INSERT INTO orders (id, tenant_id, store_id, external_id, number, status, " +
                "    payment_method, placed_at, on_hold) " +
                "VALUES (?, ?, ?, 'EXT-CVG-CITIES', '#CVG-CITIES', 'new'::order_status, 'cod', now(), false)",
                orderId, tenantId, storeId);
        jdbc.update(
                "INSERT INTO order_items (id, tenant_id, order_id, variant_id, quantity, raw) " +
                "VALUES (gen_random_uuid(), ?, ?, ?, 1, '{\"price\":\"150.00\",\"quantity\":1}'::jsonb)",
                tenantId, orderId, variantId);
        jdbc.update(
                "INSERT INTO shipments (id, tenant_id, order_id, tracking_number, internal_state, shipment_leg, raw) " +
                "VALUES (?, ?, ?, 'CVG-CITIES-1', 'delivered', 'forward', " +
                "    '{\"type\":{\"code\":10},\"dropOffAddress\":{\"city\":{\"name\":\"Cairo\"}}}'::jsonb)",
                shipmentId, tenantId, orderId);

        ResponseEntity<Map> cities = get("/api/v1/analytics/sales/cities?period=today", Map.class);
        assertThat(cities.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat((List<?>) cities.getBody().get("cities")).isNotEmpty();

        jdbc.update("DELETE FROM shipments WHERE id = ?", shipmentId);
        jdbc.update("DELETE FROM order_items WHERE order_id = ?", orderId);
        jdbc.update("DELETE FROM orders WHERE id = ?", orderId);
    }

    @Test
    void analyticsSalesVariantsAndProducts_reflectSeededSoldLine() {
        UUID orderId = UUID.randomUUID();
        jdbc.update(
                "INSERT INTO orders (id, tenant_id, store_id, external_id, number, status, " +
                "    payment_method, placed_at, on_hold) " +
                "VALUES (?, ?, ?, 'EXT-CVG-ANALYTICS', '#CVG-ANALYTICS', 'new'::order_status, " +
                "    'cod', now(), false)",
                orderId, tenantId, storeId);
        jdbc.update(
                "INSERT INTO order_items (id, tenant_id, order_id, variant_id, quantity, raw) " +
                "VALUES (gen_random_uuid(), ?, ?, ?, 2, '{\"price\":\"150.00\",\"quantity\":2}'::jsonb)",
                tenantId, orderId, variantId);

        ResponseEntity<Map> variants = get("/api/v1/analytics/sales/variants?period=today", Map.class);
        assertThat(variants.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat((List<?>) variants.getBody().get("variants")).isNotEmpty();
        assertThat(((Number) ((Map<?, ?>) variants.getBody().get("totals")).get("soldUnits")).longValue())
                .isEqualTo(2);

        ResponseEntity<Map> products = get("/api/v1/analytics/sales/products?period=today", Map.class);
        assertThat(products.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat((List<?>) products.getBody().get("products")).isNotEmpty();

        jdbc.update("DELETE FROM order_items WHERE order_id = ?", orderId);
        jdbc.update("DELETE FROM orders WHERE id = ?", orderId);
    }

    @Test
    void analyticsSalesVariantsDaily_reflectSeededSoldLine() {
        UUID orderId = UUID.randomUUID();
        jdbc.update(
                "INSERT INTO orders (id, tenant_id, store_id, external_id, number, status, " +
                "    payment_method, placed_at, on_hold) " +
                "VALUES (?, ?, ?, 'EXT-CVG-B1', '#CVG-B1', 'new'::order_status, 'cod', now(), false)",
                orderId, tenantId, storeId);
        jdbc.update(
                "INSERT INTO order_items (id, tenant_id, order_id, variant_id, quantity, raw) " +
                "VALUES (gen_random_uuid(), ?, ?, ?, 3, '{\"price\":\"150.00\",\"quantity\":3}'::jsonb)",
                tenantId, orderId, variantId);

        ResponseEntity<Map> daily = get("/api/v1/analytics/sales/variants/daily?period=today&ids=" + variantId, Map.class);
        assertThat(daily.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<?, ?> v = (Map<?, ?>) ((List<?>) daily.getBody().get("variants")).get(0);
        assertThat(((Number) v.get("totalUnits")).longValue()).isGreaterThanOrEqualTo(3);

        jdbc.update("DELETE FROM order_items WHERE order_id = ?", orderId);
        jdbc.update("DELETE FROM orders WHERE id = ?", orderId);
    }

    @Test
    void analyticsMoney_reflectSeededSettledLeg() {
        UUID orderId = UUID.randomUUID();
        UUID shipmentId = UUID.randomUUID();
        jdbc.update(
                "INSERT INTO orders (id, tenant_id, store_id, external_id, number, status, " +
                "    payment_method, placed_at, on_hold) " +
                "VALUES (?, ?, ?, 'EXT-CVG-MONEY', '#CVG-MONEY', 'new'::order_status, 'cod', now(), false)",
                orderId, tenantId, storeId);
        jdbc.update(
                "INSERT INTO shipments (id, tenant_id, order_id, tracking_number, internal_state, shipment_leg, raw, " +
                "    delivered_at, settlement_status, deposited_at, deposited_amt, bosta_fees, cashout_txn_id, cashout_date) " +
                "VALUES (?, ?, ?, 'CVG-MONEY-1', 'delivered', 'forward', '{\"type\":{\"code\":10}}'::jsonb, " +
                "    now(), 'paid', now(), 400, 100, 'WEDCOD01JAN26', (now() AT TIME ZONE 'Africa/Cairo')::date)",
                shipmentId, tenantId, orderId);

        ResponseEntity<Map> fees = get("/api/v1/analytics/money/fees?period=today", Map.class);
        assertThat(fees.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((Number) ((Map<?, ?>) fees.getBody().get("shipping")).get("legs")).longValue()).isEqualTo(1);

        ResponseEntity<Map> payouts = get("/api/v1/analytics/money/payouts?period=today", Map.class);
        assertThat(payouts.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat((List<?>) payouts.getBody().get("payouts")).hasSize(1);

        ResponseEntity<Map> pipeline = get("/api/v1/analytics/money/pipeline?period=today", Map.class);
        assertThat(pipeline.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((Number) ((Map<?, ?>) pipeline.getBody().get("inYourBank")).get("shipments")).longValue())
                .isEqualTo(1);

        assertThat(get("/api/v1/analytics/money/fees/extra?period=today&groupBy=awb", Map.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(get("/api/v1/analytics/money/stuck", Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);

        jdbc.update("DELETE FROM shipments WHERE id = ?", shipmentId);
        jdbc.update("DELETE FROM orders WHERE id = ?", orderId);
    }

    @Test
    void analyticsBreakdowns_reflectSeededOrder() {
        UUID orderId = UUID.randomUUID();
        UUID shipmentId = UUID.randomUUID();
        jdbc.update(
                "INSERT INTO orders (id, tenant_id, store_id, external_id, number, status, " +
                "    payment_method, placed_at, on_hold, raw) " +
                "VALUES (?, ?, ?, 'EXT-CVG-S5', '#CVG-S5', 'new'::order_status, 'cod', now(), false, " +
                "    '{\"source_name\":\"web\",\"payment_gateway_names\":[\"Cash on Delivery (COD)\"]}'::jsonb)",
                orderId, tenantId, storeId);
        jdbc.update(
                "INSERT INTO order_items (id, tenant_id, order_id, variant_id, quantity, raw) " +
                "VALUES (gen_random_uuid(), ?, ?, ?, 1, '{\"price\":\"150.00\",\"quantity\":1}'::jsonb)",
                tenantId, orderId, variantId);
        jdbc.update(
                "INSERT INTO shipments (id, tenant_id, order_id, tracking_number, internal_state, shipment_leg, raw) " +
                "VALUES (?, ?, ?, 'CVG-S5-1', 'delivered', 'forward', '{\"type\":{\"code\":10}}'::jsonb)",
                shipmentId, tenantId, orderId);

        ResponseEntity<Map> summary = get("/api/v1/analytics/revenue/summary?period=today", Map.class);
        assertThat(summary.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((Number) ((Map<?, ?>) summary.getBody().get("current")).get("orders")).longValue()).isEqualTo(1);

        ResponseEntity<Map> payment = get("/api/v1/analytics/revenue/breakdown?period=today&by=payment", Map.class);
        assertThat(payment.getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> delivery = get("/api/v1/analytics/delivery/summary?period=today", Map.class);
        assertThat(delivery.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((Number) ((Map<?, ?>) delivery.getBody().get("current")).get("delivered")).longValue()).isEqualTo(1);
        for (String path : List.of("/api/v1/analytics/revenue/discounts?period=today",
                                   "/api/v1/analytics/revenue/heatmap?period=today",
                                   "/api/v1/analytics/delivery/failure-reasons?period=today",
                                   "/api/v1/analytics/products/extras?period=today")) {
            assertThat(get(path, Map.class).getStatusCode()).as(path).isEqualTo(HttpStatus.OK);
        }

        jdbc.update("DELETE FROM shipments WHERE id = ?", shipmentId);
        jdbc.update("DELETE FROM order_items WHERE order_id = ?", orderId);
        jdbc.update("DELETE FROM orders WHERE id = ?", orderId);
    }

    @Test
    void analyticsFinances_reflectSeededOrder() {
        UUID orderId = UUID.randomUUID();
        UUID shipmentId = UUID.randomUUID();
        jdbc.update(
                "INSERT INTO orders (id, tenant_id, store_id, external_id, number, status, " +
                "    payment_method, placed_at, on_hold, raw) " +
                "VALUES (?, ?, ?, 'EXT-CVG-S7', '#CVG-S7', 'new'::order_status, 'cod', now(), false, " +
                "    '{\"payment_gateway_names\":[\"Cash on Delivery (COD)\"]}'::jsonb)",
                orderId, tenantId, storeId);
        jdbc.update(
                "INSERT INTO order_items (id, tenant_id, order_id, variant_id, quantity, raw) " +
                "VALUES (gen_random_uuid(), ?, ?, ?, 1, '{\"price\":\"150.00\",\"quantity\":1}'::jsonb)",
                tenantId, orderId, variantId);
        jdbc.update(
                "INSERT INTO shipments (id, tenant_id, order_id, tracking_number, internal_state, shipment_leg, raw) " +
                "VALUES (?, ?, ?, 'CVG-S7-1', 'delivered', 'forward', '{\"type\":{\"code\":10}}'::jsonb)",
                shipmentId, tenantId, orderId);

        ResponseEntity<Map> orders = get("/api/v1/analytics/orders?period=today&q=CVG-S7", Map.class);
        assertThat(orders.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((Number) orders.getBody().get("total")).longValue()).isEqualTo(1);
        assertThat(((Map<?, ?>) ((List<?>) orders.getBody().get("orders")).get(0)).get("financialStatus"))
            .isEqualTo("awaiting_payout");
        ResponseEntity<Map> drawer = get("/api/v1/analytics/variants/" + variantId + "/orders", Map.class);
        assertThat(drawer.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat((List<?>) drawer.getBody().get("orders")).isNotEmpty();
        ResponseEntity<String> csv = get("/api/v1/analytics/orders/export.csv?period=today&q=CVG-S7", String.class);
        assertThat(csv.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(csv.getBody()).contains("#CVG-S7");
        for (String path : List.of("/api/v1/analytics/alerts?period=today", "/api/v1/analytics/cash-forecast")) {
            assertThat(get(path, Map.class).getStatusCode()).as(path).isEqualTo(HttpStatus.OK);
        }

        jdbc.update("DELETE FROM audit_log WHERE tenant_id = ? AND action = 'analytics_orders_export'", tenantId);
        jdbc.update("DELETE FROM shipments WHERE id = ?", shipmentId);
        jdbc.update("DELETE FROM order_items WHERE order_id = ?", orderId);
        jdbc.update("DELETE FROM orders WHERE id = ?", orderId);
    }

    @Test
    void analyticsStock_reflectSeededPiece() {
        String pieceId = "CVG-S4-" + UUID.randomUUID().toString().substring(0, 8);
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_location_id) " +
                    "VALUES (?, ?, ?, ?, ?, 'available', ?)", pieceId, tenantId, variantId, "PC-" + pieceId,
                    pieceId.substring(pieceId.length() - 6), locationId);

        ResponseEntity<Map> summary = get("/api/v1/analytics/stock/summary?period=30d", Map.class);
        assertThat(summary.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(summary.getBody().get("hasPieces")).isEqualTo(true);
        assertThat(((Number) summary.getBody().get("inWarehouse")).longValue()).isGreaterThanOrEqualTo(1);
        ResponseEntity<Map> history = get("/api/v1/analytics/pieces/" + pieceId + "/history", Map.class);
        assertThat(history.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(history.getBody().get("pieceId")).isEqualTo(pieceId);
        ResponseEntity<Map> pieces = get("/api/v1/analytics/variants/" + variantId + "/pieces", Map.class);
        assertThat(pieces.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((Number) pieces.getBody().get("total")).longValue()).isGreaterThanOrEqualTo(1);
        for (String path : List.of("/api/v1/analytics/stock/variants", "/api/v1/analytics/stock/restock",
                                   "/api/v1/analytics/settings", "/api/v1/analytics/pieces")) {
            assertThat(get(path, Map.class).getStatusCode()).as(path).isEqualTo(HttpStatus.OK);
        }

        jdbc.update("DELETE FROM pieces WHERE id = ?", pieceId);
    }

    @Test
    void analyticsCustomers_reflectSeededOrder() {
        UUID orderId = UUID.randomUUID();
        jdbc.update(
                "INSERT INTO orders (id, tenant_id, store_id, external_id, number, status, " +
                "    payment_method, placed_at, on_hold, raw, customer_name) " +
                "VALUES (?, ?, ?, 'EXT-CVG-S6', '#CVG-S6', 'new'::order_status, 'cod', now(), false, " +
                "    '{\"customer\":{\"id\":777001,\"created_at\":\"2026-01-01T00:00:00Z\"}}'::jsonb, 'Cover Age')",
                orderId, tenantId, storeId);
        jdbc.update(
                "INSERT INTO order_items (id, tenant_id, order_id, variant_id, quantity, raw) " +
                "VALUES (gen_random_uuid(), ?, ?, ?, 1, '{\"price\":\"150.00\",\"quantity\":1}'::jsonb)",
                tenantId, orderId, variantId);

        ResponseEntity<Map> summary = get("/api/v1/analytics/customers/summary?period=today", Map.class);
        assertThat(summary.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((Number) ((Map<?, ?>) summary.getBody().get("current")).get("customersWhoOrdered")).longValue())
                .isGreaterThanOrEqualTo(1);
        ResponseEntity<Map> top = get("/api/v1/analytics/customers/top", Map.class);
        assertThat(top.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((Number) top.getBody().get("totalCustomers")).longValue()).isGreaterThanOrEqualTo(1);
        for (String path : List.of("/api/v1/analytics/customers/by-governorate", "/api/v1/analytics/customers/cohorts",
                                   "/api/v1/analytics/customers/watch")) {
            assertThat(get(path, Map.class).getStatusCode()).as(path).isEqualTo(HttpStatus.OK);
        }

        jdbc.update("DELETE FROM order_items WHERE order_id = ?", orderId);
        jdbc.update("DELETE FROM orders WHERE id = ?", orderId);
    }

    @Test
    void analyticsProfitAndInventorySync_reflectSeededOrder() {
        UUID orderId = UUID.randomUUID();
        jdbc.update(
                "INSERT INTO orders (id, tenant_id, store_id, external_id, number, status, " +
                "    payment_method, placed_at, on_hold, raw) " +
                "VALUES (?, ?, ?, 'EXT-CVG-S10', '#CVG-S10', 'new'::order_status, 'cod', now(), false, '{}'::jsonb)",
                orderId, tenantId, storeId);
        jdbc.update(
                "INSERT INTO order_items (id, tenant_id, order_id, variant_id, quantity, raw) " +
                "VALUES (gen_random_uuid(), ?, ?, ?, 1, '{\"price\":\"150.00\",\"quantity\":1}'::jsonb)",
                tenantId, orderId, variantId);

        ResponseEntity<Map> summary = get("/api/v1/analytics/profit/summary?period=today", Map.class);
        assertThat(summary.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((Number) ((Map<?, ?>) summary.getBody().get("coverage")).get("variantsSold")).longValue())
                .isGreaterThanOrEqualTo(1);
        ResponseEntity<Map> skus = get("/api/v1/analytics/profit/skus?period=today", Map.class);
        assertThat(skus.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((Number) skus.getBody().get("total")).longValue()).isGreaterThanOrEqualTo(1);
        ResponseEntity<Map> status = get("/api/v1/analytics/inventory-sync/status", Map.class);
        assertThat(status.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((Number) status.getBody().get("variantsTotal")).longValue()).isGreaterThanOrEqualTo(1);
        assertThat(get("/api/v1/analytics/profit/by-product-type?period=today", Map.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        jdbc.update("DELETE FROM order_items WHERE order_id = ?", orderId);
        jdbc.update("DELETE FROM orders WHERE id = ?", orderId);
    }

    @Test
    void transfersList_returnsSeededOpenTransfer() {
        UUID destId = UUID.randomUUID();
        UUID transferId = UUID.randomUUID();
        jdbc.update(
            "INSERT INTO locations (id, tenant_id, name, type, is_default, is_fulfillment) " +
            "VALUES (?, ?, 'CVG Transfer Dest', 'showroom', false, false)",
            destId, tenantId);
        jdbc.update(
            "INSERT INTO transfers (id, tenant_id, transfer_type, destination_location_id, status, created_by) " +
            "VALUES (?, ?, 'showroom', ?, 'preparing', ?)",
            transferId, tenantId, destId, ownerUserId);

        ResponseEntity<List> resp = get("/api/v1/transfers", List.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(resp.getBody()).isNotEmpty();

        jdbc.update("DELETE FROM transfers WHERE id = ?", transferId);
        jdbc.update("DELETE FROM locations WHERE id = ?", destId);
    }

    @Test
    void transferDetail_returnsSeededTransferWithLines() {
        UUID destId = UUID.randomUUID();
        UUID transferId = UUID.randomUUID();
        jdbc.update(
            "INSERT INTO locations (id, tenant_id, name, type, is_default, is_fulfillment) " +
            "VALUES (?, ?, 'CVG Transfer Dest 2', 'showroom', false, false)",
            destId, tenantId);
        jdbc.update(
            "INSERT INTO transfers (id, tenant_id, transfer_type, destination_location_id, status, created_by) " +
            "VALUES (?, ?, 'showroom', ?, 'preparing', ?)",
            transferId, tenantId, destId, ownerUserId);

        ResponseEntity<Map> resp = get("/api/v1/transfers/" + transferId, Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(resp.getBody().get("id")).isEqualTo(transferId.toString());
        assertThat(resp.getBody()).containsKey("lines");

        jdbc.update("DELETE FROM transfers WHERE id = ?", transferId);
        jdbc.update("DELETE FROM locations WHERE id = ?", destId);
    }

    @Test
    void returnablePieces_returnsSeededTransferredOutPieceAtLocation() {
        UUID locId = UUID.randomUUID();
        String pieceId = UlidGenerator.generate();
        jdbc.update(
            "INSERT INTO locations (id, tenant_id, name, type, is_default, is_fulfillment) " +
            "VALUES (?, ?, 'CVG Return Source', 'warehouse', false, false)",
            locId, tenantId);
        jdbc.update(
            "INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_location_id) " +
            "VALUES (?, ?, ?, ?, 'P' || LPAD((abs(hashtext(?)) % 999999 + 1)::text, 6, '0'), " +
            "        'transferred_out'::piece_status, ?)",
            pieceId, tenantId, variantId, "PC-" + pieceId, pieceId, locId);

        ResponseEntity<List> resp = get("/api/v1/transfers/returnable-pieces?locationId=" + locId, List.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = resp.getBody();
        assertThat(items).anyMatch(row -> pieceId.equals(row.get("id")));

        jdbc.update("DELETE FROM pieces WHERE id = ?", pieceId);
        jdbc.update("DELETE FROM locations WHERE id = ?", locId);
    }

    // ── Phase A: Inventory backend endpoints ────────────────────────────────────

    @Test
    void inventoryStock_reflectsSeededPiece_andNullsCommittedWhenLocationScoped() {
        String pieceId = UlidGenerator.generate();
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_location_id) " +
                    "VALUES (?, ?, ?, ?, 'P' || LPAD((abs(hashtext(?)) % 999999 + 1)::text, 6, '0'), " +
                    "        'available'::piece_status, ?)",
                    pieceId, tenantId, variantId, "PC-" + pieceId, pieceId, locationId);

        // Tenant-wide: committed present (0, no open orders), on_hand/available = 1.
        ResponseEntity<Map> resp = get("/api/v1/inventory/stock", Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) resp.getBody().get("items");
        Map<String, Object> variant = items.stream()
            .flatMap(p -> ((List<Map<String, Object>>) p.get("variants")).stream())
            .filter(v -> variantId.toString().equals(v.get("id")))
            .findFirst()
            .orElseThrow(() -> new AssertionError("seeded variant not found in /inventory/stock"));
        assertThat(((Number) variant.get("onHand")).longValue()).isEqualTo(1L);
        assertThat(((Number) variant.get("committed")).longValue()).isEqualTo(0L);
        assertThat(((Number) variant.get("available")).longValue()).isEqualTo(1L);
        assertThat(variant.get("shopifySync")).isEqualTo("none");

        // Location-scoped: committed must be absent (null), not a fake 0.
        ResponseEntity<Map> locResp = get("/api/v1/inventory/stock?locationId=" + locationId, Map.class);
        assertThat(locResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> locItems = (List<Map<String, Object>>) locResp.getBody().get("items");
        Map<String, Object> locVariant = locItems.stream()
            .flatMap(p -> ((List<Map<String, Object>>) p.get("variants")).stream())
            .filter(v -> variantId.toString().equals(v.get("id")))
            .findFirst()
            .orElseThrow(() -> new AssertionError("seeded variant not found in location-scoped /inventory/stock"));
        assertThat(locVariant.get("committed"))
            .as("committed must be null when locationId is set — it has no location")
            .isNull();
        assertThat(((Number) locVariant.get("onHand")).longValue()).isEqualTo(1L);
        assertThat(((Number) locVariant.get("available")).longValue()).isEqualTo(1L);
    }

    @Test
    void inventoryVariantBreakdown_reflectsSeededPieceAcrossLocations() {
        String pieceId = UlidGenerator.generate();
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_location_id) " +
                    "VALUES (?, ?, ?, ?, 'P' || LPAD((abs(hashtext(?)) % 999999 + 1)::text, 6, '0'), " +
                    "        'available'::piece_status, ?)",
                    pieceId, tenantId, variantId, "PC-" + pieceId, pieceId, locationId);

        ResponseEntity<Map> resp = get("/api/v1/inventory/variants/" + variantId + "/breakdown", Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((Number) resp.getBody().get("onHand")).longValue()).isEqualTo(1L);
        assertThat(((Number) resp.getBody().get("committed")).longValue()).isEqualTo(0L);
        assertThat(((Number) resp.getBody().get("available")).longValue()).isEqualTo(1L);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> locations = (List<Map<String, Object>>) resp.getBody().get("locations");
        Map<String, Object> loc = locations.stream()
            .filter(l -> locationId.toString().equals(l.get("locationId")))
            .findFirst()
            .orElseThrow(() -> new AssertionError("fixture location not in breakdown"));
        assertThat(((Number) loc.get("onHand")).longValue()).isEqualTo(1L);
        assertThat(((Number) loc.get("available")).longValue()).isEqualTo(1L);

        assertThat(resp.getBody()).containsKey("recentMovements");
    }

    @Test
    void inventoryBreakdown_reflectsSeededPhaseCounts() {
        String availId  = UlidGenerator.generate();
        String courierId = UlidGenerator.generate();
        String damagedId = UlidGenerator.generate();
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status) " +
                    "VALUES (?, ?, ?, ?, 'P' || LPAD((abs(hashtext(?)) % 999999 + 1)::text, 6, '0'), 'available'::piece_status)",
                    availId, tenantId, variantId, "PC-" + availId, availId);
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status) " +
                    "VALUES (?, ?, ?, ?, 'P' || LPAD((abs(hashtext(?)) % 999999 + 1)::text, 6, '0'), 'with_courier'::piece_status)",
                    courierId, tenantId, variantId, "PC-" + courierId, courierId);
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status) " +
                    "VALUES (?, ?, ?, ?, 'P' || LPAD((abs(hashtext(?)) % 999999 + 1)::text, 6, '0'), 'damaged'::piece_status)",
                    damagedId, tenantId, variantId, "PC-" + damagedId, damagedId);

        ResponseEntity<Map> resp = get("/api/v1/inventory/breakdown", Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((Number) resp.getBody().get("inWarehouse")).longValue()).isGreaterThanOrEqualTo(1L);
        assertThat(((Number) resp.getBody().get("onTheWayOut")).longValue()).isGreaterThanOrEqualTo(1L);
        assertThat(((Number) resp.getBody().get("problem")).longValue()).isGreaterThanOrEqualTo(1L);
    }

    @Test
    void inventoryPieces_returnsSeededPieceWithOrderAndTracking() {
        UUID orderId = UUID.randomUUID();
        String pieceId = UlidGenerator.generate();
        jdbc.update("INSERT INTO orders (id, tenant_id, store_id, external_id, number, status, on_hold) " +
                    "VALUES (?, ?, ?, 'EXT-CVG-PIECES', '#CVG-PIECES', 'new'::order_status, false)",
                    orderId, tenantId, storeId);
        jdbc.update("INSERT INTO shipments (tenant_id, order_id, provider, tracking_number, internal_state, shipment_leg) " +
                    "VALUES (?, ?, 'bosta', 'TN-CVG-PIECES', 'created'::shipment_internal_state, 'forward')",
                    tenantId, orderId);
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, " +
                    "    current_location_id, current_order_id) " +
                    "VALUES (?, ?, ?, ?, 'P' || LPAD((abs(hashtext(?)) % 999999 + 1)::text, 6, '0'), " +
                    "        'reserved'::piece_status, ?, ?)",
                    pieceId, tenantId, variantId, "PC-" + pieceId, pieceId, locationId, orderId);

        ResponseEntity<Map> resp = get("/api/v1/inventory/pieces?status=reserved", Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) resp.getBody().get("items");
        Map<String, Object> row = items.stream()
            .filter(r -> pieceId.equals(r.get("id")))
            .findFirst()
            .orElseThrow(() -> new AssertionError("seeded piece not found in /inventory/pieces"));
        assertThat(row.get("orderNumber")).isEqualTo("#CVG-PIECES");
        assertThat(row.get("trackingNumber")).isEqualTo("TN-CVG-PIECES");
        assertThat(row.get("locationName")).isNotNull();

        jdbc.update("DELETE FROM shipments WHERE order_id = ?", orderId);
    }

    @Test
    void inventoryMovements_unionsAdjustmentAndStockTakeRows() {
        UUID sessionId = UUID.randomUUID();
        UUID batchId = UUID.randomUUID();
        jdbc.update("INSERT INTO shopify_inventory_adjustments " +
                    "(tenant_id, batch_id, variant_id, location_id, delta, trigger_type, trigger_id, status) " +
                    "VALUES (?, ?, ?, ?, 5, 'receiving_session', 'CVG-RCPT-1', 'applied')",
                    tenantId, batchId, variantId, locationId);

        jdbc.update("INSERT INTO stock_take_sessions (id, tenant_id, status, scope_type, location_id, opened_by, finalized_by, finalized_at) " +
                    "VALUES (?, ?, 'finalized', 'all', ?, ?, ?, now())",
                    sessionId, tenantId, locationId, ownerUserId, ownerUserId);
        jdbc.update("INSERT INTO stock_take_shopify_syncs (id, tenant_id, session_id, status, payload) " +
                    "VALUES (gen_random_uuid(), ?, ?, 'pushed', " +
                    "        ('{\"locationId\":\"' || ? || '\",\"deltas\":{\"' || ? || '\":3}}')::jsonb)",
                    tenantId, sessionId, locationId, variantId);

        try {
            ResponseEntity<Map> resp = get("/api/v1/inventory/movements", Map.class);
            assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> items = (List<Map<String, Object>>) resp.getBody().get("items");

            Map<String, Object> adjRow = items.stream()
                .filter(r -> "adjustment".equals(r.get("source")) && variantId.toString().equals(r.get("variantId")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("seeded adjustment row not found in /inventory/movements"));
            assertThat(((Number) adjRow.get("delta")).intValue()).isEqualTo(5);
            assertThat(adjRow.get("syncStatus")).isEqualTo("synced");

            Map<String, Object> stRow = items.stream()
                .filter(r -> "stock_take".equals(r.get("source")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("seeded stock_take row not found in /inventory/movements"));
            assertThat(((Number) stRow.get("delta")).intValue())
                .as("stock-take delta must be the NEGATED sum of write-off magnitudes (a decrement)")
                .isEqualTo(-3);
            assertThat(stRow.get("syncStatus")).isEqualTo("synced");
            assertThat(stRow.get("variantId")).isNull();
        } finally {
            jdbc.update("DELETE FROM shopify_inventory_adjustments WHERE batch_id = ?", batchId);
            jdbc.update("DELETE FROM stock_take_shopify_syncs WHERE session_id = ?", sessionId);
            jdbc.update("DELETE FROM stock_take_sessions WHERE id = ?", sessionId);
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private String base() { return "http://localhost:" + port; }

    @SuppressWarnings("unchecked")
    /** Returns & exchanges Step 1: seeds one courier-return leg for this tenant and one for another. */
    private UUID[] seedReturnCaseLegs(String suffix) {
        UUID orderId = UUID.randomUUID();
        jdbc.update("INSERT INTO orders (id, tenant_id, store_id, external_id, number, status, payment_method, placed_at, on_hold) " +
                    "VALUES (?, ?, ?, ?, ?, 'delivered'::order_status, 'cod', now(), false)",
                    orderId, tenantId, storeId, "EXT-CVG-RC-" + suffix, "#CVG-RC-" + suffix);
        jdbc.update("INSERT INTO shipments (tenant_id, order_id, provider, tracking_number, internal_state, shipment_leg) " +
                    "VALUES (?, ?, 'bosta', ?, 'with_courier'::shipment_internal_state, 'return')", tenantId, orderId, "55510" + suffix + "1");
        UUID otherTenant = UUID.randomUUID(), otherStore = UUID.randomUUID(), otherOrder = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name) VALUES (?, 'Cov RC Other')", otherTenant);
        jdbc.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status) VALUES (?, ?, 'shopify', ?, 'disconnected')",
                    otherStore, otherTenant, "cov-rc-" + suffix + ".myshopify.com");
        jdbc.update("INSERT INTO orders (id, tenant_id, store_id, external_id, number, status, payment_method, placed_at, on_hold) " +
                    "VALUES (?, ?, ?, ?, ?, 'delivered'::order_status, 'cod', now(), false)",
                    otherOrder, otherTenant, otherStore, "EXT-CVG-RC-B-" + suffix, "#CVG-RC-B-" + suffix);
        jdbc.update("INSERT INTO shipments (tenant_id, order_id, provider, tracking_number, internal_state, shipment_leg) " +
                    "VALUES (?, ?, 'bosta', ?, 'with_courier'::shipment_internal_state, 'return')", otherTenant, otherOrder, "55510" + suffix + "2");
        return new UUID[]{orderId, otherTenant};
    }

    private void cleanReturnCaseLegs(UUID[] seeded) {
        jdbc.update("DELETE FROM shipments WHERE order_id = ?", seeded[0]);
        jdbc.update("DELETE FROM orders WHERE id = ?", seeded[0]);
        jdbc.update("DELETE FROM shipments WHERE tenant_id = ?", seeded[1]);
        jdbc.update("DELETE FROM orders    WHERE tenant_id = ?", seeded[1]);
        jdbc.update("DELETE FROM stores    WHERE tenant_id = ?", seeded[1]);
        jdbc.update("DELETE FROM tenants   WHERE id = ?", seeded[1]);
    }

    @Test
    @SuppressWarnings("unchecked")
    void returnsExchanges_list_crossTenantIsolated_withSameTenantPositiveControl() {
        UUID[] seeded = seedReturnCaseLegs("7");
        try {
            ResponseEntity<Map> resp = get("/api/v1/returns-exchanges", Map.class);
            assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
            List<Map<String, Object>> items = (List<Map<String, Object>>) resp.getBody().get("items");
            assertThat(items).as("same-tenant positive control").anyMatch(r -> "5551071".equals(r.get("reference")));
            assertThat(items).as("other tenant's leg must never appear").noneMatch(r -> "5551072".equals(r.get("reference")));
        } finally {
            cleanReturnCaseLegs(seeded);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void returnsExchanges_counts_crossTenantIsolated_withSameTenantPositiveControl() {
        UUID[] seeded = seedReturnCaseLegs("8");
        try {
            ResponseEntity<Map> mine = get("/api/v1/returns-exchanges/counts?q=5551081", Map.class);
            assertThat(mine.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat((Map<String, Object>) mine.getBody().get("stages")).as("positive control").containsEntry("all", 1);
            ResponseEntity<Map> theirs = get("/api/v1/returns-exchanges/counts?q=5551082", Map.class);
            assertThat((Map<String, Object>) theirs.getBody().get("stages")).as("other tenant's leg is never counted").containsEntry("all", 0);
        } finally {
            cleanReturnCaseLegs(seeded);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void bazarEvents_listDetailPrices_reflectSeededEvent() {
        jdbc.update("UPDATE tenants SET bazar_enabled = true WHERE id = ?", tenantId);
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(ownerToken);
        h.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> created = rest.exchange(base() + "/api/v1/bazar-events", HttpMethod.POST,
            new HttpEntity<>(Map.of("name", "CVG Bazar", "startsOn", "2026-12-01", "endsOn", "2026-12-02",
                "locationName", "CVG Bazar Hall"), h), Map.class);
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID eventId = UUID.fromString((String) created.getBody().get("id"));
        UUID transferId = UUID.fromString((String) created.getBody().get("transfer_id"));
        UUID hallId = UUID.fromString((String) created.getBody().get("location_id"));
        jdbc.update("INSERT INTO bazar_event_prices (tenant_id, event_id, variant_id, price, source) " +
                    "VALUES (?, ?, ?, 100, 'override')", tenantId, eventId, variantId);
        try {
            ResponseEntity<List> list = get("/api/v1/bazar-events", List.class);
            assertThat(list.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat((List<Map<String, Object>>) list.getBody())
                .anyMatch(e -> eventId.toString().equals(e.get("id")));

            ResponseEntity<Map> detail = get("/api/v1/bazar-events/" + eventId, Map.class);
            assertThat(detail.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(detail.getBody().get("name")).isEqualTo("CVG Bazar");

            ResponseEntity<List> prices = get("/api/v1/bazar-events/" + eventId + "/prices", List.class);
            assertThat(prices.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(prices.getBody()).hasSize(1);
        } finally {
            jdbc.update("DELETE FROM bazar_event_prices WHERE event_id = ?", eventId);
            jdbc.update("DELETE FROM bazar_events WHERE id = ?", eventId);
            jdbc.update("DELETE FROM transfers WHERE id = ?", transferId);
            jdbc.update("DELETE FROM locations WHERE id = ?", hallId);
            jdbc.update("UPDATE tenants SET bazar_enabled = false WHERE id = ?", tenantId);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void bazarSales_list_reflectsSeededSale() {
        jdbc.update("UPDATE tenants SET bazar_enabled = true WHERE id = ?", tenantId);
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(ownerToken);
        h.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> created = rest.exchange(base() + "/api/v1/bazar-events", HttpMethod.POST,
            new HttpEntity<>(Map.of("name", "CVG Sales Bazar", "startsOn", "2026-12-01", "endsOn", "2026-12-02",
                "locationName", "CVG Sales Hall"), h), Map.class);
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID eventId = UUID.fromString((String) created.getBody().get("id"));
        UUID transferId = UUID.fromString((String) created.getBody().get("transfer_id"));
        UUID hallId = UUID.fromString((String) created.getBody().get("location_id"));
        String pieceId = com.traceability.inventory.UlidGenerator.generate();
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_location_id) " +
            "VALUES (?, ?, ?, ?, 'P' || LPAD((abs(hashtext(?)) % 999999 + 1)::text, 6, '0'), 'sold', ?)",
            pieceId, tenantId, variantId, "PC-" + pieceId, pieceId, hallId);
        UUID lineId = jdbc.queryForObject("INSERT INTO transfer_lines (tenant_id, transfer_id, variant_id, qty_out, qty_sold) " +
            "VALUES (?, ?, ?, 1, 1) RETURNING id", UUID.class, tenantId, transferId, variantId);
        UUID tpId = jdbc.queryForObject("INSERT INTO transfer_pieces (tenant_id, transfer_id, line_id, piece_id, outcome) " +
            "VALUES (?, ?, ?, ?, 'sold') RETURNING id", UUID.class, tenantId, transferId, lineId, pieceId);
        UUID saleId = jdbc.queryForObject("INSERT INTO bazar_sales (tenant_id, event_id, transfer_piece_id, piece_id, " +
            "variant_id, price, price_source, sale_number, sold_by, business_day, client_request_id) " +
            "VALUES (?, ?, ?, ?, ?, 100, 'override', 900001, ?, current_date, 'cvg-sale-1') RETURNING id",
            UUID.class, tenantId, eventId, tpId, pieceId, variantId, ownerUserId);
        jdbc.update("INSERT INTO bazar_payments (tenant_id, event_id, sale_id, method, amount, kind, created_by) " +
            "VALUES (?, ?, ?, 'cash', 100, 'payment', ?)", tenantId, eventId, saleId, ownerUserId);
        try {
            ResponseEntity<Map> sales = get("/api/v1/bazar-events/" + eventId + "/sales", Map.class);
            assertThat(sales.getStatusCode()).isEqualTo(HttpStatus.OK);
            List<Map<String, Object>> items = (List<Map<String, Object>>) sales.getBody().get("items");
            assertThat(items).hasSize(1);
            assertThat(items.get(0).get("id")).isEqualTo(saleId.toString());
            assertThat(items.get(0).get("method")).isEqualTo("cash");
        } finally {
            jdbc.update("DELETE FROM bazar_payments WHERE sale_id = ?", saleId);
            jdbc.update("DELETE FROM bazar_sales WHERE id = ?", saleId);
            jdbc.update("DELETE FROM transfer_pieces WHERE id = ?", tpId);
            jdbc.update("DELETE FROM transfer_lines WHERE id = ?", lineId);
            jdbc.update("DELETE FROM piece_events WHERE piece_id = ?", pieceId);
            jdbc.update("DELETE FROM pieces WHERE id = ?", pieceId);
            jdbc.update("DELETE FROM bazar_events WHERE id = ?", eventId);
            jdbc.update("DELETE FROM transfers WHERE id = ?", transferId);
            jdbc.update("DELETE FROM locations WHERE id = ?", hallId);
            jdbc.update("UPDATE tenants SET bazar_enabled = false WHERE id = ?", tenantId);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void bazarToday_reflectsSeededSale() {
        jdbc.update("UPDATE tenants SET bazar_enabled = true WHERE id = ?", tenantId);
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(ownerToken);
        h.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> created = rest.exchange(base() + "/api/v1/bazar-events", HttpMethod.POST,
            new HttpEntity<>(Map.of("name", "CVG Today Bazar", "startsOn", "2026-12-01", "endsOn", "2026-12-02",
                "locationName", "CVG Today Hall"), h), Map.class);
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID eventId = UUID.fromString((String) created.getBody().get("id"));
        UUID transferId = UUID.fromString((String) created.getBody().get("transfer_id"));
        UUID hallId = UUID.fromString((String) created.getBody().get("location_id"));
        String pieceId = com.traceability.inventory.UlidGenerator.generate();
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, current_location_id) " +
            "VALUES (?, ?, ?, ?, 'P' || LPAD((abs(hashtext(?)) % 999999 + 1)::text, 6, '0'), 'sold', ?)",
            pieceId, tenantId, variantId, "PC-" + pieceId, pieceId, hallId);
        UUID lineId = jdbc.queryForObject("INSERT INTO transfer_lines (tenant_id, transfer_id, variant_id, qty_out, qty_sold) " +
            "VALUES (?, ?, ?, 1, 1) RETURNING id", UUID.class, tenantId, transferId, variantId);
        UUID tpId = jdbc.queryForObject("INSERT INTO transfer_pieces (tenant_id, transfer_id, line_id, piece_id, outcome) " +
            "VALUES (?, ?, ?, ?, 'sold') RETURNING id", UUID.class, tenantId, transferId, lineId, pieceId);
        UUID saleId = jdbc.queryForObject("INSERT INTO bazar_sales (tenant_id, event_id, transfer_piece_id, piece_id, " +
            "variant_id, price, price_source, sale_number, sold_by, business_day, client_request_id) " +
            "VALUES (?, ?, ?, ?, ?, 100, 'override', 900002, ?, (now() AT TIME ZONE 'Africa/Cairo')::date, 'cvg-today-1') RETURNING id",
            UUID.class, tenantId, eventId, tpId, pieceId, variantId, ownerUserId);
        jdbc.update("INSERT INTO bazar_payments (tenant_id, event_id, sale_id, method, amount, kind, created_by) " +
            "VALUES (?, ?, ?, 'cash', 100, 'payment', ?)", tenantId, eventId, saleId, ownerUserId);
        try {
            ResponseEntity<Map> today = get("/api/v1/bazar-events/" + eventId + "/today", Map.class);
            assertThat(today.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(today.getBody().get("sale_count")).isEqualTo(1);
            assertThat(new java.math.BigDecimal(String.valueOf(today.getBody().get("total"))))
                .isEqualByComparingTo("100");
            assertThat((List<?>) today.getBody().get("per_seller")).hasSize(1);
        } finally {
            jdbc.update("DELETE FROM bazar_payments WHERE sale_id = ?", saleId);
            jdbc.update("DELETE FROM bazar_sales WHERE id = ?", saleId);
            jdbc.update("DELETE FROM transfer_pieces WHERE id = ?", tpId);
            jdbc.update("DELETE FROM transfer_lines WHERE id = ?", lineId);
            jdbc.update("DELETE FROM piece_events WHERE piece_id = ?", pieceId);
            jdbc.update("DELETE FROM pieces WHERE id = ?", pieceId);
            jdbc.update("DELETE FROM bazar_events WHERE id = ?", eventId);
            jdbc.update("DELETE FROM transfers WHERE id = ?", transferId);
            jdbc.update("DELETE FROM locations WHERE id = ?", hallId);
            jdbc.update("UPDATE tenants SET bazar_enabled = false WHERE id = ?", tenantId);
        }
    }

    private <T> ResponseEntity<T> get(String path, Class<T> type) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(ownerToken);
        return (ResponseEntity<T>) rest.exchange(
                base() + path, HttpMethod.GET, new HttpEntity<>(headers), type);
    }
}
