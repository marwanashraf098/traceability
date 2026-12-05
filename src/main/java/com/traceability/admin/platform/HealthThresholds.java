package com.traceability.admin.platform;

import java.time.Duration;

/**
 * Super admin A3b — every threshold of the Health page's tiles and of the founder alerts, in one place. The alert
 * thresholds (ALERT_*) are the "red" lines of the tiles, so a red tile and a firing alert always agree.
 */
public final class HealthThresholds {

    private HealthThresholds() {}

    // ── founder alerts (red) ─────────────────────────────────────────────────────────────────────────────────────
    /** A tenant's oldest unprocessed Shopify webhook older than this → webhook_stall. */
    public static final Duration ALERT_WEBHOOK_STALL = Duration.ofMinutes(5);
    /** The newest JobRunr server heartbeat older than this (or no server) → job_heartbeat_stale. */
    public static final Duration ALERT_HEARTBEAT_STALE = Duration.ofMinutes(2);
    /** More FAILED JobRunr jobs than this in the last 15 minutes → failed_jobs. */
    public static final long ALERT_FAILED_JOBS_15M = 10;
    /** Client connections above this share of max_connections → connections_high. */
    public static final int ALERT_CONNECTIONS_PCT = 80;
    /** Bosta status poll older than this for a tenant that needs polling → bosta_poll_stale. */
    public static final Duration ALERT_BOSTA_POLL_STALE = Duration.ofMinutes(30);
    /** A disconnected store with at least this many (non-compliance) webhooks in the last hour → disconnected_store_webhooks. */
    public static final long ALERT_DISCONNECTED_WEBHOOKS_1H = 1;

    // ── amber (watch) ────────────────────────────────────────────────────────────────────────────────────────────
    public static final Duration WATCH_WEBHOOK_STALL = Duration.ofMinutes(2);
    public static final Duration WATCH_BOSTA_POLL_STALE = Duration.ofMinutes(15);
    public static final int WATCH_CONNECTIONS_PCT = 60;
    public static final Duration WATCH_LONGEST_QUERY = Duration.ofSeconds(60);
    public static final Duration WATCH_IDLE_IN_TX = Duration.ofSeconds(60);
    public static final Duration ALERT_IDLE_IN_TX = Duration.ofMinutes(5);

    // ── founder alert e-mails ────────────────────────────────────────────────────────────────────────────────────
    /** While an alert keeps firing it is e-mailed again every this often. */
    public static final Duration RENOTIFY_EVERY = Duration.ofHours(2);
    /** Webhooks a disconnected store legitimately keeps getting after an uninstall / pause — not counted. */
    public static final java.util.List<String> AFTER_DISCONNECT_TOPICS = java.util.List.of(
            "app/uninstalled", "shop/redact", "customers/redact", "customers/data_request", "app/scopes_update");
    /** Grace after disconnected_at before a webhook of that store counts as "still arriving". */
    public static final Duration DISCONNECT_GRACE = Duration.ofMinutes(5);
}
