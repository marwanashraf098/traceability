package com.traceability.admin.platform;

import com.traceability.integrations.bosta.BostaKeyHealth;
import com.traceability.tenancy.TenantContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Super admin A3b — one tenant's integration health, read under that tenant ({@link AdminTenantLoop}) in a read-only
 * transaction on app_user + RLS with a 5 s statement timeout. Counts and timestamps only — never a payload, a customer
 * field or an error text (Bosta error rows are only counted).
 *
 * <p>Definitions:
 * <ul>
 *   <li><b>Shopify webhooks received / processed</b> in the last 15 min / 1 h — received = rows whose received_at is in
 *       the window; processed = those with processed_at set. Counted through the existing processed_at / unprocessed
 *       indexes (a processed row's processed_at is never before its received_at), never a scan by received_at.</li>
 *   <li><b>Oldest unprocessed</b> — as the JobRunr watchdog's stall probe: processed_at and process_error NULL, received
 *       in the last 48 h.</li>
 *   <li><b>Bosta errors (1 h)</b> — Bosta webhook_events 'failed' plus discovery failures of the last hour, minus
 *       {@link BostaErrorNoise}.</li>
 *   <li><b>Bosta poll</b> — needed while the tenant has an active Bosta account whose key isn't known bad
 *       ({@link BostaKeyHealth#knownBadSql}) and a non-terminal Bosta shipment (the status poll skips everyone else);
 *       last poll = the newest shipments.last_polled_at among those shipments (stamped by every poll).</li>
 *   <li><b>Disconnected store still receiving</b> — webhooks in the last hour for the shop of a disconnected store,
 *       more than {@link HealthThresholds#DISCONNECT_GRACE} after it disconnected, leaving out
 *       {@link HealthThresholds#AFTER_DISCONNECT_TOPICS}.</li>
 * </ul>
 */
@Service
public class TenantHealthFacts {

    private final JdbcTemplate jdbc;

    public TenantHealthFacts(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** {@code shopDomain} never leaves the job's memory — the snapshot keeps {@code storeId} only. */
    public record DisconnectedStore(java.util.UUID storeId, String shopDomain, Instant disconnectedAt, long webhooksLastHour) {
        public DisconnectedStore(String shopDomain, Instant disconnectedAt, long webhooksLastHour) {
            this(null, shopDomain, disconnectedAt, webhooksLastHour);
        }
    }

    public record Facts(long received15m, long processed15m, long received1h, long processed1h, long failed1h,
                        Instant oldestUnprocessedAt, boolean bostaAccount, boolean bostaKeyRejected,
                        boolean bostaPollNeeded, Instant bostaLastPolledAt, long bostaErrors1h,
                        List<DisconnectedStore> disconnectedStores) {}

    static final String WEBHOOKS_SQL = """
            SELECT
              (SELECT count(*) FROM shopify_webhook_events WHERE processed_at > now() - interval '15 minutes'
                  AND received_at > now() - interval '15 minutes') AS processed15,
              (SELECT count(*) FROM shopify_webhook_events WHERE processed_at IS NULL
                  AND received_at > now() - interval '15 minutes') AS pending15,
              (SELECT count(*) FROM shopify_webhook_events WHERE processed_at > now() - interval '1 hour'
                  AND received_at > now() - interval '1 hour') AS processed60,
              (SELECT count(*) FROM shopify_webhook_events WHERE processed_at IS NULL
                  AND received_at > now() - interval '1 hour') AS pending60,
              (SELECT count(*) FROM shopify_webhook_events WHERE processed_at IS NULL AND process_error IS NOT NULL
                  AND received_at > now() - interval '1 hour') AS failed60,
              (SELECT min(received_at) FROM shopify_webhook_events WHERE processed_at IS NULL AND process_error IS NULL
                  AND received_at > now() - interval '48 hours') AS oldest_unprocessed""";

    @Transactional(readOnly = true)
    public Facts read(UUID tenantId) {
        if (!tenantId.equals(TenantContext.get())) throw new IllegalStateException("tenant context mismatch");
        jdbc.execute(AdminTenantLoop.STATEMENT_TIMEOUT_SQL);

        Map<String, Object> w = AdminTimings.time("health.webhooks", () -> jdbc.queryForMap(WEBHOOKS_SQL));
        long processed15 = n(w.get("processed15")), pending15 = n(w.get("pending15"));
        long processed60 = n(w.get("processed60")), pending60 = n(w.get("pending60"));

        Map<String, Object> b = AdminTimings.time("health.bosta", () -> jdbc.queryForMap("""
                SELECT EXISTS (SELECT 1 FROM courier_accounts ca WHERE ca.tenant_id = ? AND ca.provider = 'bosta'
                                 AND ca.status = 'active') AS account,
                       EXISTS (SELECT 1 FROM courier_accounts ca WHERE ca.tenant_id = ? AND ca.provider = 'bosta'
                                 AND ca.status = 'active' AND %s) AS key_bad,
                       EXISTS (SELECT 1 FROM shipments s WHERE s.tenant_id = ? AND s.provider = 'bosta'
                                 AND s.internal_state NOT IN ('delivered','returned','lost','terminated','cancelled'))
                           AS open_shipments,
                       (SELECT max(s.last_polled_at) FROM shipments s WHERE s.tenant_id = ? AND s.provider = 'bosta'
                                 AND s.internal_state NOT IN ('delivered','returned','lost','terminated','cancelled'))
                           AS last_polled,
                       (SELECT count(*) FROM webhook_events e WHERE e.status = 'failed'
                                 AND e.received_at > now() - interval '1 hour' AND e.tenant_id = ?
                                 AND e.source IN ('bosta', 'bosta_poll', 'bosta_poll_discovery') AND %s)
                       + (SELECT count(*) FROM bosta_discovery_failures f WHERE f.tenant_id = ?
                                 AND f.last_failed_at > now() - interval '1 hour' AND %s) AS errors""".formatted(
                        BostaKeyHealth.knownBadSql("ca"), BostaErrorNoise.notNoiseSql("e.error"),
                        BostaErrorNoise.notNoiseSql("f.last_error")),
                tenantId, tenantId, tenantId, tenantId, tenantId, tenantId));
        boolean account = Boolean.TRUE.equals(b.get("account"));
        boolean keyBad = Boolean.TRUE.equals(b.get("key_bad"));
        boolean pollNeeded = account && !keyBad && Boolean.TRUE.equals(b.get("open_shipments"));

        String[] topics = HealthThresholds.AFTER_DISCONNECT_TOPICS.toArray(new String[0]);
        long graceSeconds = HealthThresholds.DISCONNECT_GRACE.toSeconds();
        List<DisconnectedStore> stores = AdminTimings.time("health.disconnected", () -> jdbc.query("""
                SELECT st.id, st.shop_domain, st.disconnected_at,
                       (SELECT count(*) FROM shopify_webhook_events e
                         WHERE e.shop_domain = st.shop_domain AND NOT (e.topic = ANY (?::text[]))
                           AND e.received_at > GREATEST(now() - interval '1 hour',
                                                        COALESCE(st.disconnected_at, now() - interval '1 hour')
                                                          + make_interval(secs => ?))
                           AND (e.processed_at > now() - interval '1 hour' OR e.processed_at IS NULL)) AS n
                  FROM stores st
                 WHERE st.tenant_id = ? AND st.status = 'disconnected'
                 ORDER BY st.shop_domain""",
                (rs, i) -> new DisconnectedStore(rs.getObject("id", UUID.class), rs.getString("shop_domain"), ts(rs.getTimestamp("disconnected_at")),
                        rs.getLong("n")),
                topics, graceSeconds, tenantId));

        return new Facts(processed15 + pending15, processed15, processed60 + pending60, processed60,
                n(w.get("failed60")), ts(w.get("oldest_unprocessed")), account, keyBad, pollNeeded,
                pollNeeded ? ts(b.get("last_polled")) : null, n(b.get("errors")), stores);
    }

    private static long n(Object o) {
        return o == null ? 0 : ((Number) o).longValue();
    }

    private static Instant ts(Object t) {
        if (t == null) return null;
        if (t instanceof Timestamp x) return x.toInstant();
        if (t instanceof java.time.OffsetDateTime x) return x.toInstant();
        if (t instanceof Instant x) return x;
        throw new IllegalStateException("unexpected timestamp type " + t.getClass().getSimpleName());
    }
}
