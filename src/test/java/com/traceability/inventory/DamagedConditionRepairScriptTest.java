package com.traceability.inventory;

import com.traceability.TestPostgres;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * scripts/ops/2026-12-01-damaged-condition-repair.sql through real psql in the database container (B1 decision 7):
 *   c1 dry run (default): prints the per-tenant counts, changes nothing
 *   c2 apply=yes: only status = 'damaged' AND condition = 'good' rows become condition 'damaged' (no other row, no
 *      event); re-running finds nothing
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DamagedConditionRepairScriptTest {

    static final String SCRIPT = "2026-12-01-damaged-condition-repair.sql";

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

    @Autowired JdbcTemplate jdbc;
    final AtomicInteger seq = new AtomicInteger();

    @Test
    void c1_c2_dryRunThenApply() throws Exception {
        UUID a = tenant("Alpha"), b = tenant("Beta");
        String a1 = piece(a, "damaged", "good"), a2 = piece(a, "damaged", "good"), b1 = piece(b, "damaged", "good");
        String ok = piece(a, "damaged", "damaged"), avail = piece(b, "available", "good");
        int events = jdbc.queryForObject("SELECT COUNT(*) FROM piece_events", Integer.class);

        ExecResult dry = psql(false);
        assertThat(dry.getExitCode()).as(dry.getStderr()).isZero();
        assertThat(dry.getStdout()).contains("Tenant Alpha").contains("Tenant Beta").contains("Dry run: ROLLBACK");
        assertThat(conditions(a1, a2, b1, ok, avail)).containsExactly("good", "good", "good", "damaged", "good");

        ExecResult apply = psql(true);
        assertThat(apply.getExitCode()).as(apply.getStderr()).isZero();
        assertThat(apply.getStdout()).contains("apply=yes: COMMIT");
        assertThat(conditions(a1, a2, b1, ok, avail)).containsExactly("damaged", "damaged", "damaged", "damaged", "good");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM piece_events", Integer.class)).isEqualTo(events);
        assertThat(jdbc.queryForObject("SELECT status::text FROM pieces WHERE id = ?", String.class, a1)).isEqualTo("damaged");

        ExecResult again = psql(true);
        assertThat(again.getExitCode()).isZero();
        assertThat(again.getStdout()).containsPattern("total_to_fix\\s*\\n-+\\n\\s*0");
    }

    private List<String> conditions(String... ids) {
        List<String> out = new ArrayList<>();
        for (String id : ids) out.add(jdbc.queryForObject("SELECT condition FROM pieces WHERE id = ?", String.class, id));
        return out;
    }

    private ExecResult psql(boolean apply) throws Exception {
        POSTGRES.copyFileToContainer(MountableFile.forHostPath("scripts/ops/" + SCRIPT), "/tmp/" + SCRIPT);
        List<String> cmd = new ArrayList<>(List.of("psql", "-U", "postgres", "-d", "traceability_test", "-v", "ON_ERROR_STOP=1"));
        if (apply) { cmd.add("-v"); cmd.add("apply=yes"); }
        cmd.add("-f"); cmd.add("/tmp/" + SCRIPT);
        return POSTGRES.execInContainer(cmd.toArray(String[]::new));
    }

    private UUID tenant(String name) {
        UUID t = UUID.randomUUID(), store = UUID.randomUUID(), product = UUID.randomUUID(), variant = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name) VALUES (?, ?)", t, "Tenant " + name);
        jdbc.update("INSERT INTO stores (id, tenant_id, platform, shop_domain, status) VALUES (?, ?, 'shopify', ?, 'connected')",
            store, t, name.toLowerCase() + "-" + t.toString().substring(0, 6) + ".myshopify.com");
        jdbc.update("INSERT INTO products (id, tenant_id, store_id, external_id, title, status) VALUES (?, ?, ?, ?, 'P', 'active')",
            product, t, store, "gid://shopify/Product/" + product);
        jdbc.update("INSERT INTO variants (id, tenant_id, product_id, external_id, title, sku) VALUES (?, ?, ?, ?, 'V', ?)",
            variant, t, product, "gid://shopify/ProductVariant/" + variant, "SKU-" + variant.toString().substring(0, 6));
        return t;
    }

    private String piece(UUID tenant, String status, String condition) {
        String id = String.format("01DMGCOND%017d", seq.incrementAndGet());
        UUID variant = jdbc.queryForObject("SELECT id FROM variants WHERE tenant_id = ? LIMIT 1", UUID.class, tenant);
        jdbc.update("INSERT INTO pieces (id, tenant_id, variant_id, barcode, short_code, status, condition) " +
            "VALUES (?, ?, ?, ?, ?, ?::piece_status, ?)", id, tenant, variant, "DC-" + id, "C" + (1000000 + seq.get()),
            status, condition);
        return id;
    }
}
