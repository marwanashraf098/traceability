package com.traceability.admin.snapshot;

import java.time.Duration;
import java.time.Instant;

/**
 * Super admin A3p — THE tier rules of the background snapshot: how often a tenant is recomputed, and what is computed.
 * Pure (no database, {@code now} passed in) — {@code SnapshotTiersTest}.
 *
 * <p>First match wins:
 * <ol>
 *   <li>{@link Tier#QUIET} (flagged) — the founder flagged the tenant Test account or Ignore in health checks. Only the
 *       cheap facts: the Merchants core (stores, couriers, pieces, last activity, open requests, owner) and — unless
 *       ignored in health — its health facts. No last-30-days order numbers, no stock-sync summary.</li>
 *   <li>{@link Tier#ACTIVE} — any activity within {@link #ACTIVITY_WINDOW}: a warehouse piece event, a merchant order
 *       placed, or a live integration signal from its health facts (a Shopify webhook in the last hour or one still
 *       unprocessed, a store disconnected but still receiving webhooks, Bosta polling needed, a Bosta error in the
 *       last hour). Everything, every run.</li>
 *   <li>{@link Tier#QUIET} — no connected Shopify store AND no barcoded pieces (the signup that never did anything).
 *       Everything (cheap by construction — these tenants have no rows to count), at most every
 *       {@link #QUIET_EVERY}.</li>
 *   <li>{@link Tier#DORMANT} — everything else. Everything, at most every {@link #DORMANT_EVERY}.</li>
 * </ol>
 * Activity is checked before "no store, no pieces" so a store that was disconnected days ago with orders still
 * arriving keeps its full numbers every run.
 */
public final class SnapshotTiers {

    private SnapshotTiers() {}

    public enum Tier {
        QUIET, ACTIVE, DORMANT;

        public String wire() {
            return name().toLowerCase();
        }

        public static Tier of(String wire) {
            return wire == null ? null : valueOf(wire.toUpperCase());
        }
    }

    /** Why the tier was picked (stored with the row: a flag change makes the tenant due at once). */
    public enum Reason { FLAGGED, ACTIVITY, NO_STORE_NO_PIECES, NONE }

    public static final Duration RUN_EVERY = Duration.ofMinutes(5);
    public static final Duration ACTIVITY_WINDOW = Duration.ofDays(30);
    public static final Duration DORMANT_EVERY = Duration.ofMinutes(30);
    public static final Duration QUIET_EVERY = Duration.ofMinutes(60);
    /** Runs start every 5 min and take a few seconds: a row this close to its interval counts as due. */
    public static final Duration SLACK = Duration.ofMinutes(1);
    /** A row older than its interval plus this is overdue (the snapshot is stale). */
    public static final Duration OVERDUE_GRACE = Duration.ofMinutes(10);
    /** The founder alerts use a tenant's facts only while its row is at most this old. */
    public static final Duration ALERT_MAX_AGE = Duration.ofMinutes(10);

    /**
     * @param flaggedTest       founder flag is_test
     * @param ignoredInHealth   founder flag ignore_in_health
     * @param storeConnected    a stores row is 'connected'
     * @param pieces            barcoded pieces
     * @param lastActivityAt    newest warehouse piece event
     * @param lastOrderAt       newest merchant order placed_at
     * @param liveIntegration   the health facts show live traffic or a need (see the class comment); false when unknown
     */
    public record Inputs(boolean flaggedTest, boolean ignoredInHealth, boolean storeConnected, long pieces,
                         Instant lastActivityAt, Instant lastOrderAt, boolean liveIntegration) {}

    public record Decision(Tier tier, Reason reason) {
        /** Flagged tenants get the cheap facts only. */
        public boolean full() {
            return reason != Reason.FLAGGED;
        }
    }

    public static Decision decide(Inputs in, Instant now) {
        if (in.flaggedTest() || in.ignoredInHealth()) return new Decision(Tier.QUIET, Reason.FLAGGED);
        Instant since = now.minus(ACTIVITY_WINDOW);
        if (in.liveIntegration() || after(in.lastActivityAt(), since) || after(in.lastOrderAt(), since)) {
            return new Decision(Tier.ACTIVE, Reason.ACTIVITY);
        }
        if (!in.storeConnected() && in.pieces() == 0) return new Decision(Tier.QUIET, Reason.NO_STORE_NO_PIECES);
        return new Decision(Tier.DORMANT, Reason.NONE);
    }

    public static Duration interval(Tier tier) {
        return switch (tier) {
            case ACTIVE -> RUN_EVERY;
            case DORMANT -> DORMANT_EVERY;
            case QUIET -> QUIET_EVERY;
        };
    }

    /**
     * Should a run recompute this tenant now? Always when it has no row, when the founder flags no longer match why
     * its tier was picked (flagged then, not now, or the other way round), and for ACTIVE; DORMANT / QUIET once their
     * interval (less {@link #SLACK}) has passed.
     */
    public static boolean due(Tier tier, Reason reason, Instant computedAt, boolean flaggedNow, Instant now) {
        if (tier == null || computedAt == null) return true;
        if ((reason == Reason.FLAGGED) != flaggedNow) return true;
        if (tier == Tier.ACTIVE) return true;
        return !computedAt.isAfter(now.minus(interval(tier)).plus(SLACK));
    }

    /**
     * The row is older than its tier allows: an ACTIVE row older than {@link #ALERT_MAX_AGE} (two runs missed), a
     * DORMANT / QUIET row older than its interval + {@link #OVERDUE_GRACE}. Any overdue row = the snapshot is stale.
     */
    public static boolean overdue(Tier tier, Instant computedAt, Instant now) {
        if (tier == null || computedAt == null) return true;
        Duration allowed = tier == Tier.ACTIVE ? ALERT_MAX_AGE : interval(tier).plus(OVERDUE_GRACE);
        return computedAt.isBefore(now.minus(allowed));
    }

    /** May the founder alerts use this row's facts? Only while at most {@link #ALERT_MAX_AGE} old. */
    public static boolean freshForAlerts(Instant computedAt, Instant now) {
        return computedAt != null && !computedAt.isBefore(now.minus(ALERT_MAX_AGE));
    }

    private static boolean after(Instant at, Instant since) {
        return at != null && at.isAfter(since);
    }
}
