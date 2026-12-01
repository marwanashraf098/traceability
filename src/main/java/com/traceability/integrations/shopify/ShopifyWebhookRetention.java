package com.traceability.integrations.shopify;

import com.traceability.tenancy.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.flyway.FlywayDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Retention for shopify_webhook_events (write-churn slice B, 2026-10-21). Nothing ever deleted these rows: ~6k a day,
 * ~25 MB, almost all of it payload_raw in TOAST.
 *
 * <p>Deletes only PROCESSED rows (processed_at set — superseded ones included) received before the tenant's cutoff:
 * <pre>
 *   cutoff = LEAST(now() - days, the oldest received_at of the tenant's rows that can still run)
 * </pre>
 * A pending, retry-due or failed row is never deleted, at any age. "Can still run" is processed_at IS NULL, except
 * an exhausted failure (process_error set, next_retry_at NULL) received more than {@link #EXHAUSTED_IGNORED_DAYS}
 * days ago — one dead row must not freeze a tenant's cutoff forever. Why the cutoff: the ordering check
 * ({@link ShopifyWebhookProcessorJob#supersededReason}) looks for a LATER processed event for the same object, with
 * no lower time bound, and the manual reprocess can run an old event at any age — so a processed row newer than
 * any event that can still run must stay. Rows older than every runnable event can never supersede one.
 *
 * <p>Why {@code days} ≥ {@link #MIN_DAYS}: the insert's dedupe is ON CONFLICT (webhook_id) against the stored row,
 * and Shopify redelivers a webhook for up to 48 h. A smaller value refuses to run (logged), deleting nothing.
 *
 * <p>Mechanics: the tenant list is a cross-tenant read of tenant ids only, on the owner pool (the
 * RefundDetailsPurgeJob pattern); every read and delete then runs per tenant in TenantContext.runAs under RLS.
 * Deletes run in chunks (2026-12-01, DB perf follow-ups): one DELETE statement of at most {@code batchSize} rows
 * (the tenant's oldest qualifying rows, cutoff re-evaluated per chunk), one short transaction each, {@code pauseMs}
 * between chunks so the catch-up never spikes disk IO, tenants taken round-robin one chunk at a time, at most
 * {@code maxPerRun} rows per run — a backlog clears over several nights instead of one long transaction. customer_data_requests.webhook_event_id has no FK on purpose
 * (V143): a data request outlives its event, and the GDPR export / redact find webhook rows by order or customer,
 * never by that id. Logs counts only.
 */
@Service
public class ShopifyWebhookRetention {

    private static final Logger log = LoggerFactory.getLogger(ShopifyWebhookRetention.class);

    public static final int MIN_DAYS = 3;
    public static final int EXHAUSTED_IGNORED_DAYS = 30;

    /** The tenant's ids that may go, oldest first. Args: tenant, days, tenant, limit. */
    static final String QUALIFYING_IDS =
        "SELECT id FROM shopify_webhook_events " +
        "WHERE tenant_id = ? AND processed_at IS NOT NULL " +
        "  AND received_at < LEAST(now() - (? * INTERVAL '1 day'), COALESCE((" +
        "        SELECT min(r.received_at) FROM shopify_webhook_events r " +
        "        WHERE r.tenant_id = ? AND r.processed_at IS NULL " +
        "          AND NOT (r.process_error IS NOT NULL AND r.next_retry_at IS NULL " +
        "                   AND r.received_at < now() - INTERVAL '" + EXHAUSTED_IGNORED_DAYS + " days')" +
        "      ), 'infinity'::timestamptz)) " +
        "ORDER BY received_at " +
        "LIMIT ?";

    public record Result(boolean refused, int total, Map<UUID, Integer> perTenant) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final JdbcTemplate ownerJdbc;
    private final int days, batchSize, maxPerRun;
    private final long pauseMs;

    @Autowired
    public ShopifyWebhookRetention(JdbcTemplate jdbc,
                                   PlatformTransactionManager txm,
                                   @FlywayDataSource DataSource ownerDs,
                                   @Value("${traced.webhook-retention.days:7}") int days,
                                   @Value("${traced.webhook-retention.batch-size:5000}") int batchSize,
                                   @Value("${traced.webhook-retention.max-per-run:80000}") int maxPerRun,
                                   @Value("${traced.webhook-retention.pause-ms:1000}") long pauseMs) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txm);
        this.ownerJdbc = new JdbcTemplate(ownerDs);
        this.days = days;
        this.batchSize = Math.max(1, batchSize);
        this.maxPerRun = Math.max(0, maxPerRun);
        this.pauseMs = Math.max(0, pauseMs);
    }

    public Result run() {
        if (days < MIN_DAYS) {
            log.error("Shopify webhook retention refused: traced.webhook-retention.days={} is under {} " +
                "(Shopify redelivers for up to 48 h; the dedupe needs the row) — nothing deleted", days, MIN_DAYS);
            return new Result(true, 0, Map.of());
        }
        List<UUID> tenants = ownerJdbc.queryForList(
            "SELECT DISTINCT tenant_id FROM shopify_webhook_events " +
            "WHERE processed_at IS NOT NULL AND received_at < now() - (? * INTERVAL '1 day')", UUID.class, days);
        Map<UUID, Integer> perTenant = new LinkedHashMap<>();
        // Round-robin, one chunk per tenant per round: a big tenant's backlog can't starve the others of the cap,
        // and every chunk is its own short DELETE statement + transaction, with a pause between chunks.
        List<UUID> active = new ArrayList<>(tenants);
        int total = 0;
        boolean first = true;
        try {
            while (!active.isEmpty() && total < maxPerRun) {
                for (Iterator<UUID> it = active.iterator(); it.hasNext() && total < maxPerRun; ) {
                    UUID tenantId = it.next();
                    int want = Math.min(batchSize, maxPerRun - total);
                    if (!first && pauseMs > 0) Thread.sleep(pauseMs);
                    first = false;
                    int n;
                    try {
                        n = deleteChunk(tenantId, want);
                    } catch (Exception e) {
                        log.warn("Shopify webhook retention failed for tenant {}: {}", tenantId, e.getClass().getSimpleName());
                        it.remove();
                        continue;
                    }
                    total += n;
                    if (n > 0) perTenant.merge(tenantId, n, Integer::sum);
                    if (n < want) it.remove();   // nothing more qualifies for this tenant
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        perTenant.forEach((t, n) -> log.info("Shopify webhook retention tenant={} deleted={}", t, n));
        log.info("Shopify webhook retention run: deleted={} tenants={} (keep {} days, cap {} per run, chunk {}{})",
            total, perTenant.size(), days, maxPerRun, batchSize, total >= maxPerRun ? " — cap reached, the rest next run" : "");
        return new Result(false, total, perTenant);
    }

    /**
     * One chunk: the tenant's oldest qualifying rows, at most {@code limit}, in ONE statement and one short
     * transaction under RLS. The cutoff (and so every safety rule) is re-evaluated for every chunk.
     */
    private int deleteChunk(UUID tenantId, int limit) {
        Integer n = TenantContext.runAs(tenantId, () -> tx.execute(s -> jdbc.update(
            "DELETE FROM shopify_webhook_events WHERE tenant_id = ? AND processed_at IS NOT NULL " +
            "AND id IN (" + QUALIFYING_IDS + ")",
            tenantId, tenantId, days, tenantId, limit)));
        return n == null ? 0 : n;
    }
}
