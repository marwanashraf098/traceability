package com.traceability.admin.platform;

import com.traceability.admin.platform.HealthRules.Level;
import com.traceability.admin.platform.HealthRules.TenantInput;
import com.traceability.admin.platform.TenantHealthFacts.DisconnectedStore;
import com.traceability.admin.platform.TenantHealthFacts.Facts;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Super admin A3b — {@link HealthRules}: each founder alert at its threshold edge, the tile levels, and "unknown never
 * fires" (null parts).
 *
 * Revert checks (2026-12-05): webhook_stall compared with WATCH (2 min) instead of ALERT (5 min) → w2 red; the
 * connections rule using ≥ WATCH_CONNECTIONS_PCT → c1 red; bosta_poll_stale firing when the poll isn't needed → b3 red.
 */
class HealthRulesTest {

    static final Instant NOW = Instant.parse("2026-12-05T12:00:00Z");
    static final UUID T = UUID.randomUUID();

    static Instant ago(Duration d) {
        return NOW.minus(d);
    }

    static Facts facts(Instant oldestUnprocessed, boolean pollNeeded, Instant lastPoll, long webhooksAfterDisconnect) {
        List<DisconnectedStore> ds = webhooksAfterDisconnect < 0 ? List.of()
                : List.of(new DisconnectedStore("x.myshopify.com", ago(Duration.ofDays(1)), webhooksAfterDisconnect));
        return new Facts(10, 10, 40, 40, 0, oldestUnprocessed, pollNeeded, false, pollNeeded, lastPoll, 0, ds);
    }

    static List<String> rules(Map<String, Object> platform, Facts f) {
        return HealthRules.evaluate(platform, List.of(new TenantInput(T, "Nile", f)), NOW).firings().stream()
                .map(HealthRules.Firing::ruleKey).toList();
    }

    static Map<String, Object> platform(long servers, long heartbeatAge, long failed15, long connections, long max) {
        Map<String, Object> j = new LinkedHashMap<>();
        j.put("servers", servers);
        j.put("newest_heartbeat_age_seconds", heartbeatAge);
        j.put("failed_last_15m", failed15);
        j.put("failed_last_1h", failed15);
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("jobrunr", j);
        p.put("max_connections", max);
        p.put("connections_by_state", Map.of("active", connections / 2, "idle", connections - connections / 2));
        return p;
    }

    static final Map<String, Object> OK = platform(1, 10, 0, 20, 100);

    @Test
    void w1_webhookStallOverFiveMinutes() {
        assertThat(rules(OK, facts(ago(Duration.ofMinutes(6)), false, null, -1))).containsExactly("webhook_stall");
    }

    @Test
    void w2_fourMinutesIsNotAStall_butWatch() {
        Facts f = facts(ago(Duration.ofMinutes(4)), false, null, -1);
        assertThat(rules(OK, f)).isEmpty();
        assertThat(HealthRules.shopifyLevel(List.of(new TenantInput(T, "Nile", f)), NOW)).isEqualTo(Level.AMBER);
    }

    @Test
    void j1_heartbeatStaleOrNoServer() {
        assertThat(rules(platform(1, 121, 0, 20, 100), facts(null, false, null, -1))).containsExactly("job_heartbeat_stale");
        assertThat(rules(platform(1, 120, 0, 20, 100), facts(null, false, null, -1))).isEmpty();
        assertThat(rules(platform(0, 0, 0, 20, 100), facts(null, false, null, -1))).containsExactly("job_heartbeat_stale");
    }

    @Test
    void f1_failedJobsOverTenInFifteenMinutes() {
        assertThat(rules(platform(1, 10, 11, 20, 100), facts(null, false, null, -1))).containsExactly("failed_jobs");
        assertThat(rules(platform(1, 10, 10, 20, 100), facts(null, false, null, -1))).isEmpty();
    }

    @Test
    void c1_connectionsOverEightyPercent() {
        assertThat(rules(platform(1, 10, 0, 81, 100), facts(null, false, null, -1))).containsExactly("connections_high");
        assertThat(rules(platform(1, 10, 0, 80, 100), facts(null, false, null, -1))).isEmpty();
        assertThat(HealthRules.databaseLevel(platform(1, 10, 0, 70, 100))).isEqualTo(Level.AMBER);
    }

    @Test
    void d1_disconnectedStoreStillReceiving() {
        assertThat(rules(OK, facts(null, false, null, 3))).containsExactly("disconnected_store_webhooks");
        assertThat(rules(OK, facts(null, false, null, 0))).isEmpty();
    }

    @Test
    void b1_bostaPollStaleOverThirtyMinutes() {
        assertThat(rules(OK, facts(null, true, ago(Duration.ofMinutes(31)), -1))).containsExactly("bosta_poll_stale");
        assertThat(rules(OK, facts(null, true, ago(Duration.ofMinutes(29)), -1))).isEmpty();
    }

    @Test
    void b2_neverPolledButNeeded_isStale() {
        assertThat(rules(OK, facts(null, true, null, -1))).containsExactly("bosta_poll_stale");
    }

    @Test
    void b3_pollNotNeeded_neverStale() {
        assertThat(rules(OK, facts(null, false, ago(Duration.ofDays(3)), -1))).isEmpty();
    }

    @Test
    void u1_unknownPartsNeverFire_andAreReported() {
        var ev = HealthRules.evaluate(null, List.of(new TenantInput(T, "Nile", null)), NOW);
        assertThat(ev.firings()).isEmpty();
        assertThat(ev.unknownPlatformRules()).containsExactlyInAnyOrder("job_heartbeat_stale", "failed_jobs", "connections_high");
        assertThat(ev.unknownTenants()).containsExactly(T);
        assertThat(HealthRules.jobsLevel(null)).isEqualTo(Level.GREY);
        assertThat(HealthRules.databaseLevel(null)).isEqualTo(Level.GREY);
    }

    @Test
    void n1_bostaNoiseSqlLeavesOutKnownNoise() {
        String sql = BostaErrorNoise.notNoiseSql("e.error");
        assertThat(sql).startsWith("(e.error IS NULL OR NOT (").contains("ILIKE '%429%'").contains("ILIKE '%rate limit%'");
    }

    @Test
    void m1_emailCarriesRuleTenantNumbersOnly() {
        var m = FounderAlerts.mail("FIRING", "webhook_stall", "Nile", Map.of("oldest_unprocessed_minutes", 9));
        assertThat(m.subject()).isEqualTo("FIRING — Shopify webhooks stalled — Nile");
        assertThat(m.lines()).containsExactly("Alert: Shopify webhooks stalled (webhook_stall)", "Status: FIRING",
                "Merchant: Nile", "oldest unprocessed minutes: 9");
    }
}
