package com.traceability.admin.snapshot;

import com.traceability.admin.snapshot.SnapshotTiers.Decision;
import com.traceability.admin.snapshot.SnapshotTiers.Inputs;
import com.traceability.admin.snapshot.SnapshotTiers.Reason;
import com.traceability.admin.snapshot.SnapshotTiers.Tier;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Super admin A3p — the snapshot's tier rules (pure).
 * t1 flagged (test / ignore in health) → quiet, cheap facts only — even with activity.
 * t2 activity in 30 days (piece event / order / live integration) → active, full; 31 days ago → not.
 * t3 no connected store and no pieces → quiet (full facts); a connected store or a piece → dormant.
 * t4 due: no row, flag change, active always; dormant every 30 min, quiet every 60 min (1 min slack).
 * t5 overdue: active > 10 min, dormant > 40 min, quiet > 70 min; no row = overdue.
 * t6 alerts use a row only while ≤ 10 min old.
 * r1 refresh limiter: one per 2 min across callers.
 */
class SnapshotTiersTest {

    static final Instant NOW = Instant.parse("2026-12-06T12:00:00Z");

    static Inputs in(boolean test, boolean ignored, boolean connected, long pieces, Duration activityAgo,
                     Duration orderAgo, boolean live) {
        return new Inputs(test, ignored, connected, pieces, activityAgo == null ? null : NOW.minus(activityAgo),
                orderAgo == null ? null : NOW.minus(orderAgo), live);
    }

    @Test
    void t1_flagged_isQuiet_cheap_evenWithActivity() {
        Decision d = SnapshotTiers.decide(in(true, false, true, 50, Duration.ofHours(1), Duration.ofHours(1), true), NOW);
        assertThat(d).isEqualTo(new Decision(Tier.QUIET, Reason.FLAGGED));
        assertThat(d.full()).isFalse();
        assertThat(SnapshotTiers.decide(in(false, true, false, 0, null, null, false), NOW).reason()).isEqualTo(Reason.FLAGGED);
    }

    @Test
    void t2_activityWithin30Days_isActive() {
        assertThat(SnapshotTiers.decide(in(false, false, true, 3, Duration.ofDays(29), null, false), NOW))
                .isEqualTo(new Decision(Tier.ACTIVE, Reason.ACTIVITY));
        assertThat(SnapshotTiers.decide(in(false, false, true, 3, null, Duration.ofDays(2), false), NOW).tier())
                .isEqualTo(Tier.ACTIVE);
        // Live integration signal alone (e.g. a disconnected store still sending webhooks, no store, no pieces).
        assertThat(SnapshotTiers.decide(in(false, false, false, 0, null, null, true), NOW).tier()).isEqualTo(Tier.ACTIVE);
        assertThat(SnapshotTiers.decide(in(false, false, true, 3, Duration.ofDays(31), Duration.ofDays(31), false), NOW)
                .tier()).isEqualTo(Tier.DORMANT);
        assertThat(SnapshotTiers.decide(in(false, false, true, 3, null, null, false), NOW).full()).isTrue();
    }

    @Test
    void t3_noStoreNoPieces_isQuiet_elseDormant() {
        assertThat(SnapshotTiers.decide(in(false, false, false, 0, null, null, false), NOW))
                .isEqualTo(new Decision(Tier.QUIET, Reason.NO_STORE_NO_PIECES));
        assertThat(SnapshotTiers.decide(in(false, false, false, 0, null, null, false), NOW).full()).isTrue();
        assertThat(SnapshotTiers.decide(in(false, false, true, 0, null, null, false), NOW).tier()).isEqualTo(Tier.DORMANT);
        assertThat(SnapshotTiers.decide(in(false, false, false, 1, null, null, false), NOW).tier()).isEqualTo(Tier.DORMANT);
    }

    @Test
    void t4_due() {
        assertThat(SnapshotTiers.due(null, null, null, false, NOW)).isTrue();
        assertThat(SnapshotTiers.due(Tier.ACTIVE, Reason.ACTIVITY, NOW.minusSeconds(10), false, NOW)).isTrue();
        assertThat(SnapshotTiers.due(Tier.DORMANT, Reason.NONE, NOW.minus(Duration.ofMinutes(20)), false, NOW)).isFalse();
        assertThat(SnapshotTiers.due(Tier.DORMANT, Reason.NONE, NOW.minus(Duration.ofMinutes(29)), false, NOW)).isTrue();
        assertThat(SnapshotTiers.due(Tier.QUIET, Reason.NO_STORE_NO_PIECES, NOW.minus(Duration.ofMinutes(50)), false, NOW))
                .isFalse();
        assertThat(SnapshotTiers.due(Tier.QUIET, Reason.NO_STORE_NO_PIECES, NOW.minus(Duration.ofMinutes(59)), false, NOW))
                .isTrue();
        // Flags changed since the row: due at once, both ways.
        assertThat(SnapshotTiers.due(Tier.QUIET, Reason.FLAGGED, NOW.minusSeconds(30), false, NOW)).isTrue();
        assertThat(SnapshotTiers.due(Tier.DORMANT, Reason.NONE, NOW.minusSeconds(30), true, NOW)).isTrue();
        assertThat(SnapshotTiers.due(Tier.QUIET, Reason.FLAGGED, NOW.minusSeconds(30), true, NOW)).isFalse();
    }

    @Test
    void t5_overdue() {
        assertThat(SnapshotTiers.overdue(null, null, NOW)).isTrue();
        assertThat(SnapshotTiers.overdue(Tier.ACTIVE, NOW.minus(Duration.ofMinutes(9)), NOW)).isFalse();
        assertThat(SnapshotTiers.overdue(Tier.ACTIVE, NOW.minus(Duration.ofMinutes(11)), NOW)).isTrue();
        assertThat(SnapshotTiers.overdue(Tier.DORMANT, NOW.minus(Duration.ofMinutes(39)), NOW)).isFalse();
        assertThat(SnapshotTiers.overdue(Tier.DORMANT, NOW.minus(Duration.ofMinutes(41)), NOW)).isTrue();
        assertThat(SnapshotTiers.overdue(Tier.QUIET, NOW.minus(Duration.ofMinutes(69)), NOW)).isFalse();
        assertThat(SnapshotTiers.overdue(Tier.QUIET, NOW.minus(Duration.ofMinutes(71)), NOW)).isTrue();
    }

    @Test
    void t6_alertsUseRowsAtMostTenMinutesOld() {
        assertThat(SnapshotTiers.freshForAlerts(NOW.minus(Duration.ofMinutes(10)), NOW)).isTrue();
        assertThat(SnapshotTiers.freshForAlerts(NOW.minus(Duration.ofMinutes(10)).minusSeconds(1), NOW)).isFalse();
        assertThat(SnapshotTiers.freshForAlerts(null, NOW)).isFalse();
    }

    static final class MutableClock extends Clock {
        Instant now = NOW;
        @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId z) { return this; }
        @Override public Instant instant() { return now; }
    }

    @Test
    void r1_refreshLimiter_onePerTwoMinutes() {
        MutableClock c = new MutableClock();
        SnapshotRefreshLimiter l = new SnapshotRefreshLimiter(c);
        assertThat(l.tryAcquire()).isZero();
        c.now = NOW.plusSeconds(30);
        assertThat(l.tryAcquire()).isEqualTo(90);
        c.now = NOW.plusSeconds(119);
        assertThat(l.tryAcquire()).isEqualTo(1);
        c.now = NOW.plusSeconds(120);
        assertThat(l.tryAcquire()).isZero();
    }
}
