package com.traceability.analytics;

import com.traceability.integrations.bosta.BostaDelivery;
import com.traceability.integrations.bosta.BostaGateway;
import com.traceability.integrations.bosta.BostaIngestionHelper;
import com.traceability.integrations.bosta.BostaLimiterWaitException;
import com.traceability.integrations.bosta.BostaRateLimitException;
import com.traceability.integrations.bosta.DeliveryNotFoundException;
import com.traceability.integrations.bosta.ShipmentSettlement;
import com.traceability.security.EncryptionService;
import com.traceability.tenancy.TenantContext;
import org.jobrunr.jobs.annotations.Job;
import org.jobrunr.jobs.annotations.Recurring;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.flyway.FlywayDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Analytics slice 3 — re-reads finished Bosta legs until Bosta has paid them, so the settlement
 * columns (V148) catch up with deposits and payouts that happen days after delivery (a status
 * webhook no longer fires by then).
 *
 * Reads only (Mode B): the existing per-shipment v0 GET (BostaGateway.fetchDelivery), which runs
 * at BACKGROUND priority on the shared Bosta limiter; a real Bosta 429 stops the tenant's run and backs
 * the tenant off until the next run after retry-after (rate-limit-as-reschedule, like the status
 * poll); a local limiter miss (no token in our own budget, nothing sent) is retried {@link #LIMITER_RETRIES}
 * more times, then ends the tenant's run for this hour with no backoff ("limiter wait"). A payload whose state or type differs from the stored one goes through the status poll's
 * pipeline (BostaIngestionHelper.ingestFetched → BostaWebhookJob: history, piece / order effects,
 * monotonic rules); an unchanged one writes only the fresh raw + settlement columns.
 *
 * Eligible: the tenant's Bosta legs (any type) in a terminal state, on a post-floor order, not paid,
 * not 'unresolved', Bosta still knows the tracking number. Cadence ({@link #DUE}):
 *   none      — every 12 h, from 24 h after the leg finished ({@link #NONE_SETTLE_AFTER});
 *   deposited — (never a zero cash cycle — SettlementSql.zeroCycle: nothing is owed) once a day
 *               while the leg's own next_cashout_date has passed (before today, Cairo) — Bosta's own
 *               date, so a tenant paid on several weekdays is read after each of them (2026-11-27:
 *               replaces "the day after the tenant's single payout weekday"); plus an 8-day safety
 *               net (a deposit with no or a future next_cashout_date); a never-read deposit at once;
 *   'unresolved' (no more refreshes) only when a successful read made 45+ days after the leg
 *               finished still shows no payout; such old legs are read first, oldest first.
 * At most {@code analytics.settlement.refresh-max-per-tenant} legs per tenant per run and
 * {@code analytics.settlement.refresh-max-per-run} over all tenants (the tenant order rotates each
 * run), in {@link #ORDER} (past-due deposits before never-read legs) — a big backlog drains over several hourly runs at the
 * limiter's BACKGROUND (lowest) priority instead of crowding out the status polls; each tenant's
 * INFO line says how many legs are still due.
 *
 * Tenants come from the same owner-pool courier_accounts listing BostaStatusPollJob uses; each
 * tenant's work runs as app_user under TenantContext.runAs (RLS). No new hatch.
 */
@Service
public class SettlementRefreshJob {

    private static final Logger log = LoggerFactory.getLogger(SettlementRefreshJob.class);

    private static final String ACTIVE_BOSTA_TENANTS =
        "SELECT ca.tenant_id, ca.api_key_encrypted FROM courier_accounts ca " +
        "WHERE ca.provider = 'bosta' AND ca.status = 'active'";

    /** A leg is 'unresolved' after a successful read this long after it finished, still unpaid. */
    static final String UNRESOLVED_AFTER = "45 days";

    /** payoutWeekday: kept for the log only (the most frequent payout weekday) — the cadence no longer reads it. stillDue: legs due after this run. */
    public record RefreshResult(int markedUnresolved, int selected, int refreshed, int routed, int notFound,
                                int failed, int newlyDeposited, int newlyPaid, boolean rateLimited,
                                Integer payoutWeekday, int stillDue, int limiterWaits) {}

    /**
     * A local limiter miss (no token in our own budget — {@link BostaLimiterWaitException}, nothing sent to
     * Bosta) is retried this many more times, after {@link #limiterRetryWaitMs}; still no token → the tenant's
     * run ends for this hour with NO backoff (2026-11-28: the miss used to be treated as Bosta's 429).
     */
    static final int LIMITER_RETRIES = 2;

    /**
     * A 'none' leg is read only once it finished this long ago (2026-11-28): Bosta deposits days after a
     * delivery, so a leg read the day it finished only spends a limiter token the past-due deposits need.
     */
    static final String NONE_SETTLE_AFTER = "24 hours";

    /*
     * THE refresh cadence (see the class comment). Parameters: today (Cairo date). Needs the {@code t}
     * (terminal_at) lateral of {@link #ELIGIBLE}.
     */
    static final String DUE =
        "  ( (s.settlement_status = 'none' AND t.terminal_at < now() - interval '" + NONE_SETTLE_AFTER + "' " +
        "     AND (s.settlement_refreshed_at IS NULL OR s.settlement_refreshed_at < now() - interval '12 hours')) " +
        " OR (s.settlement_status = 'deposited' AND NOT " + SettlementSql.zeroCycle("s") +
        "     AND (s.settlement_refreshed_at IS NULL " +
        "          OR (s.next_cashout_date < ?::date AND s.settlement_refreshed_at < now() - interval '20 hours') " +
        "          OR s.settlement_refreshed_at < now() - interval '8 days')) ) ";

    /*
     * THE queue order (2026-11-28 — prod: BROEK's 379 / Femine's 312 deposits past their payout date sat behind
     * never-read legs delivered that day, and a run reads only a few legs per tenant before the shared limiter
     * runs dry): (1) legs finished 45+ days ago, oldest first — they need one successful read before they may
     * become 'unresolved'; (2) deposited legs whose next_cashout_date is before today (Cairo), oldest
     * next_cashout_date first — the ones Bosta has most likely just paid; (3) everything else, the least recently
     * refreshed first (never read first), then the oldest. Parameters: today (Cairo date), twice.
     */
    static final String ORDER =
        "ORDER BY (t.terminal_at < now() - interval '" + UNRESOLVED_AFTER + "') DESC, " +
        "         CASE WHEN t.terminal_at < now() - interval '" + UNRESOLVED_AFTER + "' THEN t.terminal_at END ASC, " +
        "         (s.settlement_status = 'deposited' AND s.next_cashout_date < ?::date) DESC, " +
        "         CASE WHEN s.settlement_status = 'deposited' AND s.next_cashout_date < ?::date " +
        "              THEN s.next_cashout_date END ASC, " +
        "         s.settlement_refreshed_at ASC NULLS FIRST, s.created_at ASC ";

    /* The eligible legs (FROM … WHERE, without the cadence). Parameters: override domains, override days, tenant id. */
    private static final String ELIGIBLE =
        "FROM shipments s" + SettlementSql.floorJoin("s") +
        "CROSS JOIN LATERAL (SELECT " + SettlementSql.terminalAt("s") + " AS terminal_at) t " +
        "WHERE s.tenant_id = ? AND s.provider = 'bosta' AND s.tracking_number IS NOT NULL " +
        "  AND s.provider_not_found_at IS NULL " +
        "  AND s.internal_state IN " + SettlementSql.TERMINAL_STATES +
        // Rule (c) (CancelledOrders): a cancelled order's legs are read only when it was cancelled AFTER Bosta's
        // pickup — those carry real fees and settle like any other leg.
        "  AND " + CancelledOrders.countsSql("fo") + " AND " + SettlementSql.POST_FLOOR + " AND ";

    private record Leg(UUID id, String tn, Integer providerState, String typeValue, String status) {}

    private final JdbcTemplate ownerJdbc;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final EncryptionService encryption;
    private final BostaGateway bosta;
    private final BostaIngestionHelper ingestion;
    private final AnalyticsFloorOverrides overrides;
    private final Clock clock;
    private final int maxPerTenant;
    private final int maxPerRun;
    private final boolean enabled;
    private final java.util.concurrent.atomic.AtomicInteger rotation = new java.util.concurrent.atomic.AtomicInteger();
    private final Map<UUID, Long> retryUntilByTenant = new ConcurrentHashMap<>();
    private volatile long limiterRetryWaitMs = 5000;

    /** The pause before retrying a local limiter miss (default 5 s; tests set it small). */
    @Value("${analytics.settlement.limiter-retry-wait-ms:5000}")
    public void setLimiterRetryWaitMs(long ms) {
        this.limiterRetryWaitMs = Math.max(0, ms);
    }

    public SettlementRefreshJob(DataSource ownerDs, JdbcTemplate jdbc, PlatformTransactionManager txm,
                                EncryptionService encryption, BostaGateway bosta, BostaIngestionHelper ingestion,
                                AnalyticsFloorOverrides overrides, Clock clock, int maxPerTenant, boolean enabled) {
        this(ownerDs, jdbc, txm, encryption, bosta, ingestion, overrides, clock, maxPerTenant, Integer.MAX_VALUE, enabled);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public SettlementRefreshJob(@FlywayDataSource DataSource ownerDs,
                                JdbcTemplate jdbc,
                                PlatformTransactionManager txm,
                                EncryptionService encryption,
                                BostaGateway bosta,
                                BostaIngestionHelper ingestion,
                                AnalyticsFloorOverrides overrides,
                                Clock clock,
                                @Value("${analytics.settlement.refresh-max-per-tenant:100}") int maxPerTenant,
                                @Value("${analytics.settlement.refresh-max-per-run:300}") int maxPerRun,
                                @Value("${analytics.settlement.refresh-enabled:true}") boolean enabled) {
        this.ownerJdbc = new JdbcTemplate(ownerDs);
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txm);
        this.encryption = encryption;
        this.bosta = bosta;
        this.ingestion = ingestion;
        this.overrides = overrides;
        this.clock = clock;
        this.maxPerTenant = maxPerTenant;
        this.maxPerRun = maxPerRun;
        this.enabled = enabled;
    }

    @Recurring(id = "bosta-settlement-refresh", cron = "23 * * * *", zoneId = "UTC")
    @Job(name = "Bosta settlement refresh")
    public void refreshAll() {
        if (!enabled) return;
        List<Map<String, Object>> tenants = new java.util.ArrayList<>(
            ownerJdbc.queryForList(ACTIVE_BOSTA_TENANTS + " ORDER BY ca.tenant_id"));
        // Rotate the start so a run's budget doesn't always go to the same tenants first.
        if (!tenants.isEmpty()) java.util.Collections.rotate(tenants, -(rotation.getAndIncrement() % tenants.size()));
        int budget = maxPerRun;
        for (Map<String, Object> row : tenants) {
            UUID tenantId = (UUID) row.get("tenant_id");
            if (budget <= 0) {
                log.info("Settlement refresh tenant {}: run budget ({}) used up — next run", tenantId, maxPerRun);
                continue;
            }
            Long until = retryUntilByTenant.get(tenantId);
            if (until != null && System.currentTimeMillis() < until) {
                log.info("Settlement refresh tenant {}: rate-limited — skipped this run", tenantId);
                continue;
            }
            try {
                RefreshResult r = refreshTenant(tenantId, encryption.decrypt((String) row.get("api_key_encrypted")),
                    Math.min(maxPerTenant, budget));
                budget -= r.selected();
            } catch (Exception e) {
                log.warn("Settlement refresh failed for tenant {}: {}", tenantId, e.toString());
            }
        }
    }

    /** One tenant's run (public for tests). Logs one INFO line per run. */
    public RefreshResult refreshTenant(UUID tenantId, String apiKey) {
        return refreshTenant(tenantId, apiKey, maxPerTenant);
    }

    /** One tenant's run with at most {@code limit} legs. Never calls Bosta inside a transaction. */
    public RefreshResult refreshTenant(UUID tenantId, String apiKey, int limit) {
        return TenantContext.runAs(tenantId, () -> {
            List<Integer> weekdays = tx.execute(s -> SettlementSql.payoutWeekdays(jdbc, tenantId, clock.instant()));
            Integer weekday = weekdays == null || weekdays.isEmpty() ? null : weekdays.get(0);
            java.sql.Date today = java.sql.Date.valueOf(LocalDate.now(clock.withZone(AnalyticsPeriod.CAIRO)));

            // THE queue order ({@link #ORDER}): 45+ day legs, then past-due deposits, then the rest.
            List<Leg> queue = tx.execute(s -> jdbc.query(
                "SELECT s.id, s.tracking_number, s.provider_state, s.raw->'type'->>'value' AS type_value, " +
                "       s.settlement_status, t.terminal_at " +
                ELIGIBLE + DUE + ORDER +
                "LIMIT ?",
                ps -> {
                    ps.setArray(1, ps.getConnection().createArrayOf("text", overrides.shopDomains()));
                    ps.setArray(2, ps.getConnection().createArrayOf("text", overrides.days()));
                    ps.setObject(3, tenantId);
                    ps.setDate(4, today);
                    ps.setDate(5, today);
                    ps.setDate(6, today);
                    ps.setInt(7, Math.max(limit, 0));
                },
                (rs, i) -> new Leg(rs.getObject("id", UUID.class), rs.getString("tracking_number"),
                    (Integer) rs.getObject("provider_state"), rs.getString("type_value"),
                    rs.getString("settlement_status"))));
            if (queue == null) queue = List.of();

            int refreshed = 0, routed = 0, notFound = 0, failed = 0, newlyDeposited = 0, newlyPaid = 0, limited = 0;
            int limiterWaits = 0;
            boolean rateLimited = false, limiterStopped = false;
            legs:
            for (Leg leg : queue) {
                BostaDelivery d = null;
                try {
                    for (int attempt = 0; ; attempt++) {
                        try {
                            d = bosta.fetchDelivery(apiKey, leg.tn());   // BACKGROUND priority on the shared limiter
                            break;
                        } catch (BostaLimiterWaitException e) {
                            // Our own budget had no token: nothing was sent, Bosta refused nothing.
                            limiterWaits++;
                            if (attempt >= LIMITER_RETRIES || !pause(e.getRetryAfterSeconds())) {
                                limiterStopped = true;   // this hour's run ends here; no backoff
                                break legs;
                            }
                        }
                    }
                } catch (BostaRateLimitException e) {
                    // A real Bosta 429 (or a key Bosta blocked): back the tenant off until retry-after.
                    retryUntilByTenant.put(tenantId,
                        System.currentTimeMillis() + (e.getRetryAfterSeconds() + 10) * 1000L);
                    rateLimited = true;
                    limited++;
                    break;
                } catch (DeliveryNotFoundException e) {
                    d = null;
                } catch (Exception e) {
                    failed++;
                    log.warn("Settlement refresh tenant {}: fetch of {} failed: {}", tenantId, leg.tn(), e.toString());
                    continue;
                }
                if (d == null || d.raw() == null) {
                    // Not found: paced like any attempt, never a successful read (never 'unresolved' evidence).
                    notFound++;
                    tx.execute(s -> jdbc.update(
                        "UPDATE shipments SET settlement_refreshed_at = now() WHERE id = ?", leg.id()));
                    continue;
                }
                final BostaDelivery fd = d;
                boolean changed = leg.providerState() == null || leg.providerState() != fd.stateCode()
                    || (leg.typeValue() != null && fd.type() != null && !leg.typeValue().equalsIgnoreCase(fd.type()));
                if (changed) {
                    // A status change: the status poll's own pipeline (webhook_events → BostaWebhookJob:
                    // history, piece / order effects, monotonic rules, raw + settlement). Only the
                    // settlement columns are written here (monotonic), never raw or a state.
                    ingestion.ingestFetched(tenantId, fd, "bosta_poll", leg.providerState());
                    routed++;
                    tx.execute(s -> ShipmentSettlement.applyRefreshed(jdbc, leg.id(), fd.raw()));
                } else {
                    // Same state and type: the fresh payload and its settlement only.
                    tx.execute(s -> {
                        jdbc.update("UPDATE shipments SET raw = ?::jsonb WHERE id = ?", fd.raw().toString(), leg.id());
                        return ShipmentSettlement.applyRefreshed(jdbc, leg.id(), fd.raw());
                    });
                }
                refreshed++;
                String after = tx.execute(s -> jdbc.queryForObject(
                    "SELECT settlement_status FROM shipments WHERE id = ?", String.class, leg.id()));
                if ("paid".equals(after) && !"paid".equals(leg.status())) newlyPaid++;
                else if ("deposited".equals(after) && !"deposited".equals(leg.status())) newlyDeposited++;
            }

            // 'unresolved' only on evidence: a successful read made 45+ days after the leg finished
            // that still shows no payout. Stale raw, a not-found or a failed read never count.
            Integer unresolved = tx.execute(s -> jdbc.update(
                "UPDATE shipments s SET settlement_status = 'unresolved' " +
                "WHERE s.tenant_id = ? AND s.provider = 'bosta' " +
                "  AND s.settlement_status IN ('none', 'deposited') " +
                "  AND NOT " + SettlementSql.zeroCycle("s") +
                "  AND s.internal_state IN " + SettlementSql.TERMINAL_STATES +
                "  AND s.settlement_verified_at IS NOT NULL " +
                "  AND s.settlement_verified_at >= " + SettlementSql.terminalAt("s") + " + interval '" + UNRESOLVED_AFTER + "'",
                tenantId));

            // Progress: what is still due after this run (the backlog the next runs drain).
            Integer stillDue = tx.execute(s -> jdbc.query("SELECT COUNT(*) " + ELIGIBLE + DUE,
                ps -> {
                    ps.setArray(1, ps.getConnection().createArrayOf("text", overrides.shopDomains()));
                    ps.setArray(2, ps.getConnection().createArrayOf("text", overrides.days()));
                    ps.setObject(3, tenantId);
                    ps.setDate(4, today);
                }, rs -> { rs.next(); return rs.getInt(1); }));

            RefreshResult r = new RefreshResult(unresolved == null ? 0 : unresolved, queue.size(), refreshed,
                routed, notFound, failed, newlyDeposited, newlyPaid, rateLimited, weekday,
                stillDue == null ? 0 : stillDue, limiterWaits);
            log.info("Settlement refresh tenant {}: {} leg(s) refreshed of {} selected ({} status change(s) " +
                "sent through the poll pipeline), {} newly deposited, {} newly paid, {} newly unresolved, " +
                "{} not found, {} failed, {} Bosta rate limit(s) (429), {} limiter wait(s){}, {} still due", tenantId,
                refreshed, queue.size(), routed, newlyDeposited, newlyPaid, r.markedUnresolved(), notFound, failed,
                limited, limiterWaits, limiterStopped ? " — run ended on limiter wait, no backoff" : "", r.stillDue());
            return r;
        });
    }

    /** Sleeps before a limiter-miss retry: retry-after, capped at {@link #limiterRetryWaitMs}. False if interrupted. */
    private boolean pause(long retryAfterSeconds) {
        long ms = Math.min(Math.max(retryAfterSeconds, 1) * 1000L, limiterRetryWaitMs);
        if (ms <= 0) return true;
        try {
            Thread.sleep(ms);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Test hook: whether the tenant is backed off right now. */
    boolean backedOff(UUID tenantId) {
        Long until = retryUntilByTenant.get(tenantId);
        return until != null && System.currentTimeMillis() < until;
    }
}
