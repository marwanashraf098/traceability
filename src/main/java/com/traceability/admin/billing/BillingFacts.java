package com.traceability.admin.billing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.admin.platform.AdminTenantLoop;
import com.traceability.admin.platform.AdminTimings;
import com.traceability.admin.snapshot.SnapshotErrorText;
import com.traceability.billing.BillingRollout;
import com.traceability.billing.entitlements.EntitlementSettings;
import com.traceability.billing.entitlements.Entitlements;
import com.traceability.billing.entitlements.PlanUsage;
import com.traceability.tenancy.TenantContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Super admin A5a — one tenant's billing facts, read under that tenant ({@code TenantContext.runAs}) in a read-only
 * transaction on app_user + RLS with the panel's 5 s statement timeout. NOTHING here writes, calls Kashier or reads a
 * card token / agreement id / Kashier body: the card is brand + last 4 only, error codes are Kashier's short codes
 * passed through {@link SnapshotErrorText#scrub} and cut, ledger details are reduced to {@link #EVENT_DETAIL_KEYS}.
 *
 * <ul>
 *   <li>{@link #readCore} — ONE statement: the subscription (+ its own plan version's price), the active card's
 *       brand / last 4, the last charge, and the counters the founder alerts use ({@link BillingHealthRules}). Every
 *       counter about attempts / webhooks / notices / receipts is for the RUNNING Kashier mode only
 *       ({@link AdminBillingSettings#runningMode}); "paid this month" is kept per mode. The snapshot job reads it for
 *       every tenant on every run.</li>
 *   <li>{@link #readUsage} — the effective plan through {@link Entitlements#effective} (the ONE reader of plan limits —
 *       EntitlementsGuardTest.g1) and the counts through {@link PlanUsage} (the ONE count), plus plan-held pieces. At
 *       the snapshot tier's cadence.</li>
 *   <li>{@link #detail} — the Merchant 360 Billing tab, live (A2b pattern): timeline, attempts, receipts, notices, keep
 *       runs, plan-hold syncs.</li>
 * </ul>
 */
@Service
public class BillingFacts {

    /** Attempt kinds that are a charge (a card check is not). */
    static final String CHARGE_KINDS_SQL = "('first','renewal','recovery','proration')";
    /** Billing e-mails still failing after this many days stop alerting (still listed on the Billing tab). */
    static final String MAIL_ALERT_WINDOW_SQL = "interval '3 days'";
    /** A plan-hold claim unsettled this long alerts; older than the window stops alerting (still listed). */
    static final String HOLD_ALERT_WINDOW_SQL = "interval '7 days'";

    private final JdbcTemplate jdbc;
    private final Entitlements entitlements;
    private final EntitlementSettings entitlementSettings;
    private final BillingRollout rollout;
    private final AdminBillingSettings settings;

    public BillingFacts(JdbcTemplate jdbc, Entitlements entitlements, EntitlementSettings entitlementSettings,
                        BillingRollout rollout, AdminBillingSettings settings) {
        this.jdbc = jdbc;
        this.entitlements = entitlements;
        this.entitlementSettings = entitlementSettings;
        this.rollout = rollout;
        this.settings = settings;
    }

    // ── records (stored in the snapshot — counts, codes, dates, brand + last 4 only) ─────────────────────────────

    public record Subscription(String state, String planCode, String interval, Integer planVersion, String mode,
                               Long amountMinor, Instant currentPeriodStart, Instant currentPeriodEnd,
                               Instant trialEndsAt, String trialEndReason, boolean cancelAtPeriodEnd,
                               String cancelSource, String scheduledPlanCode, String scheduledInterval,
                               Instant pastDueSince, Instant downgradedAt) {}

    public record Card(String brand, String last4, String mode) {}

    public record LastCharge(String kind, String status, String mode, long amountMinor, Instant at, String code) {}

    /**
     * {@code at}: when this was read (alerts use it only while ≤ 10 min old). {@code mode}: the running mode the
     * counters are for. {@code renewalAttempted}: a renewal attempt exists for the period starting at the current
     * period end; {@code renewalSkipReason}: the renewal job's skip reason for that period, if it logged one.
     */
    public record Core(Instant at, String mode, Subscription subscription, Card card, LastCharge lastCharge,
                       String paidMonth, long paidMonthLiveMinor, long paidMonthTestMinor,
                       long failed7d, long failed1h, long reached24h,
                       long stuckPending, long ambiguous, long needsReview, Instant oldestStuckAt,
                       long webhooks24h, long webhookProblems24h, long webhooksPendingOld,
                       boolean renewalAttempted, String renewalSkipReason, String downgradeHeldReason,
                       long planHoldProblems, long noticesFailed, List<String> noticeKindsFailed,
                       long receiptsFailed, long cardChecksStuck, Instant oldestCardCheckAt) {
        /** Charges with no outcome (first / renewal / recovery / proration — never a card check). */
        public long stuck() {
            return stuckPending + ambiguous + needsReview;
        }
    }

    /**
     * {@code source}: Entitlements' rule (exempt / billing_off / subscription / trial / before_paid_start / free /
     * error); limits null = unlimited. {@code refusing}: plan limits are enforced (not dry run) right now.
     */
    public record Usage(Instant at, boolean billingOn, String effectivePlan, String source, Integer piecesLimit,
                        Integer usersLimit, Integer locationsLimit, long pieces, long users, long locations,
                        long planHeldPieces, boolean refusing) {
        public boolean overLimit() {
            return over(pieces, piecesLimit) || over(users, usersLimit) || over(locations, locationsLimit);
        }

        /** Receiving refuses new pieces now: limits refused, and the pieces limit reached. */
        public boolean receivingStopped() {
            return refusing && piecesLimit != null && pieces >= piecesLimit;
        }

        private static boolean over(long used, Integer limit) {
            return limit != null && used > limit;
        }
    }

    // ── core (every run) ─────────────────────────────────────────────────────────────────────────────────────────

    static final String CORE_SQL = """
            SELECT s.state, s.plan_code, s.interval, s.plan_version, s.mode AS sub_mode,
                   s.current_period_start, s.current_period_end, s.trial_ends_at, s.trial_end_reason,
                   s.cancel_at_period_end, s.cancel_source, s.scheduled_plan_code, s.scheduled_interval,
                   s.past_due_since, s.downgraded_at,
                   (SELECT bp.amount_minor FROM billing_plans bp
                     WHERE bp.code = s.plan_code AND bp.interval = s.interval AND bp.version = s.plan_version) AS plan_amount,
                   pm.brand, pm.last4, pm.mode AS card_mode,
                   lc.kind AS lc_kind, lc.status AS lc_status, lc.mode AS lc_mode, lc.amount_minor AS lc_amount,
                   lc.at AS lc_at, lc.code AS lc_code,
                   to_char(now() AT TIME ZONE 'Africa/Cairo', 'YYYY-MM') AS paid_month,
                   pd.live AS paid_live, pd.test AS paid_test,
                   ca.failed7d, ca.failed1h, ca.reached24h, ca.stuck_pending, ca.ambiguous, ca.needs_review,
                   ca.oldest_stuck, cv.card_checks_stuck, cv.oldest_card_check,
                   wh.received24h, wh.problems24h, wh.pending_old,
                   EXISTS (SELECT 1 FROM billing_charge_attempts a
                             JOIN billing_periods p ON p.id = a.period_id AND p.tenant_id = a.tenant_id
                            WHERE a.tenant_id = x.tid AND a.kind = 'renewal'
                              AND p.period_start = s.current_period_end) AS renewal_attempted,
                   (SELECT e.details->>'reason' FROM billing_events e
                     WHERE e.tenant_id = x.tid AND e.subscription_id = s.id AND e.type = 'renewal_skipped'
                       AND (CASE WHEN e.details->>'period_end' ~ '^[0-9]{4}-[0-9]{2}-[0-9]{2}T'
                                 THEN (e.details->>'period_end')::timestamptz END) = s.current_period_end
                     ORDER BY e.created_at DESC LIMIT 1) AS skip_reason,
                   (SELECT e.details->>'reason' FROM billing_events e
                     WHERE e.tenant_id = x.tid AND e.subscription_id = s.id AND e.type = 'downgrade_held'
                       AND s.state = 'past_due' AND e.created_at >= s.past_due_since
                     ORDER BY e.created_at DESC LIMIT 1) AS held_reason,
                   (SELECT count(*) FROM plan_hold_shopify_syncs h
                     WHERE h.tenant_id = x.tid AND h.created_at > now() - %3$s
                       AND (h.status = 'failed_ambiguous'
                            OR (h.status IN ('queued','pending','failed') AND h.created_at < now() - interval '1 hour'))
                   ) AS hold_problems,
                   nf.n AS notices_failed, nf.kinds AS notice_kinds,
                   (SELECT count(*) FROM billing_receipts r
                     WHERE r.tenant_id = x.tid AND r.mode = x.mode AND r.issued_at > now() - %2$s
                       AND (r.send_status IN ('failed','unknown')
                            OR (r.send_status IN ('queued','sending') AND r.issued_at < now() - interval '30 minutes'))
                   ) AS receipts_failed
              FROM (SELECT ?::uuid AS tid, ?::text AS mode) x
              LEFT JOIN billing_subscriptions s ON s.tenant_id = x.tid
              LEFT JOIN LATERAL (
                   SELECT m.brand, m.last4, m.mode FROM billing_payment_methods m
                    WHERE m.tenant_id = x.tid AND m.status = 'active'
                    ORDER BY (m.mode = s.mode) DESC NULLS LAST, m.created_at DESC LIMIT 1) pm ON true
              LEFT JOIN LATERAL (
                   SELECT a.kind, a.status, a.mode, a.amount_minor,
                          COALESCE(a.settled_at, a.send_started_at, a.created_at) AS at,
                          COALESCE(a.last_failure_code, a.response_code) AS code
                     FROM billing_charge_attempts a
                    WHERE a.tenant_id = x.tid AND a.kind IN %1$s AND a.status <> 'queued'
                    ORDER BY a.created_at DESC, a.id DESC LIMIT 1) lc ON true
              LEFT JOIN LATERAL (
                   SELECT COALESCE(sum(a.amount_minor) FILTER (WHERE a.mode = 'live'), 0) AS live,
                          COALESCE(sum(a.amount_minor) FILTER (WHERE a.mode = 'test'), 0) AS test
                     FROM billing_charge_attempts a
                    WHERE a.tenant_id = x.tid AND a.kind IN %1$s AND a.status = 'succeeded'
                      AND COALESCE(a.settled_at, a.created_at)
                          >= date_trunc('month', now() AT TIME ZONE 'Africa/Cairo') AT TIME ZONE 'Africa/Cairo') pd ON true
              LEFT JOIN LATERAL (
                   SELECT count(*) FILTER (WHERE a.status IN ('declined','failed')
                                             AND COALESCE(a.settled_at, a.created_at) > now() - interval '7 days') AS failed7d,
                          count(*) FILTER (WHERE a.status IN ('declined','failed')
                                             AND COALESCE(a.settled_at, a.created_at) > now() - interval '1 hour') AS failed1h,
                          count(*) FILTER (WHERE a.status IN ('succeeded','declined')
                                             AND COALESCE(a.settled_at, a.created_at) > now() - interval '24 hours') AS reached24h,
                          count(*) FILTER (WHERE a.status = 'pending'
                                             AND COALESCE(a.send_started_at, a.created_at) < now()
                                                 - CASE WHEN a.kind IN ('first','recovery') THEN interval '60 minutes'
                                                        ELSE interval '30 minutes' END) AS stuck_pending,
                          count(*) FILTER (WHERE a.status = 'failed_ambiguous'
                                             AND COALESCE(a.send_started_at, a.created_at) < now() - interval '30 minutes')
                              AS ambiguous,
                          count(*) FILTER (WHERE a.status = 'needs_review') AS needs_review,
                          min(COALESCE(a.send_started_at, a.created_at)) FILTER (WHERE a.status IN
                              ('pending','failed_ambiguous','needs_review')) AS oldest_stuck
                     FROM billing_charge_attempts a
                    WHERE a.tenant_id = x.tid AND a.mode = x.mode AND a.kind IN %1$s) ca ON true
              LEFT JOIN LATERAL (
                   -- Card checks (Change card, kind 'card_verify', V285): never a charge here — only "stuck" (no outcome
                   -- 30 min after it was opened / sent, or waiting for a person).
                   SELECT count(*) AS card_checks_stuck, min(COALESCE(a.send_started_at, a.created_at)) AS oldest_card_check
                     FROM billing_charge_attempts a
                    WHERE a.tenant_id = x.tid AND a.mode = x.mode AND a.kind = 'card_verify'
                      AND (a.status = 'needs_review'
                           OR (a.status IN ('queued','pending','failed_ambiguous')
                               AND COALESCE(a.send_started_at, a.created_at) < now() - interval '30 minutes'))) cv ON true
              LEFT JOIN LATERAL (
                   SELECT count(*) FILTER (WHERE w.received_at > now() - interval '24 hours') AS received24h,
                          count(*) FILTER (WHERE w.received_at > now() - interval '24 hours'
                                             AND w.verify_result IN ('mismatch','not_found','ambiguous')) AS problems24h,
                          count(*) FILTER (WHERE w.verify_result = 'pending'
                                             AND w.received_at < now() - interval '30 minutes') AS pending_old
                     FROM billing_webhook_events w
                    WHERE w.tenant_id = x.tid AND w.mode = x.mode
                      AND (w.received_at > now() - interval '24 hours' OR w.verify_result = 'pending')) wh ON true
              LEFT JOIN LATERAL (
                   SELECT count(*) AS n, array_agg(DISTINCT b.kind ORDER BY b.kind) AS kinds
                     FROM billing_notices b
                    WHERE b.tenant_id = x.tid AND b.mode = x.mode AND b.created_at > now() - %2$s
                      AND (b.send_status IN ('failed','unknown')
                           OR (b.send_status IN ('queued','sending') AND b.created_at < now() - interval '30 minutes'))
                   ) nf ON true
            """.formatted(CHARGE_KINDS_SQL, MAIL_ALERT_WINDOW_SQL, HOLD_ALERT_WINDOW_SQL);

    @Transactional(readOnly = true)
    public Core readCore(UUID tenantId) {
        requireContext(tenantId);
        jdbc.execute(AdminTenantLoop.STATEMENT_TIMEOUT_SQL);
        String mode = settings.runningMode();
        return AdminTimings.time("billing.core", () -> jdbc.queryForObject(CORE_SQL, (rs, i) -> core(rs, mode),
                tenantId, mode));
    }

    private static Core core(ResultSet rs, String mode) throws SQLException {
        Subscription sub = rs.getString("state") == null ? null : new Subscription(
                rs.getString("state"), rs.getString("plan_code"), rs.getString("interval"),
                (Integer) rs.getObject("plan_version"), rs.getString("sub_mode"), (Long) rs.getObject("plan_amount"),
                ts(rs, "current_period_start"), ts(rs, "current_period_end"), ts(rs, "trial_ends_at"),
                rs.getString("trial_end_reason"), rs.getBoolean("cancel_at_period_end"), rs.getString("cancel_source"),
                rs.getString("scheduled_plan_code"), rs.getString("scheduled_interval"), ts(rs, "past_due_since"),
                ts(rs, "downgraded_at"));
        Card card = rs.getString("card_mode") == null ? null
                : new Card(clip(rs.getString("brand"), 40), last4(rs.getString("last4")), rs.getString("card_mode"));
        LastCharge lc = rs.getString("lc_kind") == null ? null : new LastCharge(rs.getString("lc_kind"),
                rs.getString("lc_status"), rs.getString("lc_mode"), rs.getLong("lc_amount"), ts(rs, "lc_at"),
                code(rs.getString("lc_code")));
        return new Core(Instant.now(), mode, sub, card, lc, rs.getString("paid_month"), rs.getLong("paid_live"),
                rs.getLong("paid_test"), rs.getLong("failed7d"), rs.getLong("failed1h"), rs.getLong("reached24h"),
                rs.getLong("stuck_pending"), rs.getLong("ambiguous"), rs.getLong("needs_review"),
                ts(rs, "oldest_stuck"), rs.getLong("received24h"), rs.getLong("problems24h"),
                rs.getLong("pending_old"), rs.getBoolean("renewal_attempted"), code(rs.getString("skip_reason")),
                code(rs.getString("held_reason")), rs.getLong("hold_problems"), rs.getLong("notices_failed"),
                strings(rs.getArray("notice_kinds")), rs.getLong("receipts_failed"), rs.getLong("card_checks_stuck"),
                ts(rs, "oldest_card_check"));
    }

    // ── usage (tier cadence) ─────────────────────────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public Usage readUsage(UUID tenantId) {
        requireContext(tenantId);
        jdbc.execute(AdminTenantLoop.STATEMENT_TIMEOUT_SQL);
        return AdminTimings.time("billing.usage", () -> {
            Entitlements.Effective e = entitlements.effective(tenantId);
            long pieces = PlanUsage.count(jdbc, tenantId, PlanUsage.PIECES);
            long users = PlanUsage.count(jdbc, tenantId, PlanUsage.USERS);
            long locations = PlanUsage.count(jdbc, tenantId, PlanUsage.LOCATIONS);
            Long held = jdbc.queryForObject("SELECT count(*) FROM pieces WHERE tenant_id = ? AND status = 'plan_held'",
                    Long.class, tenantId);
            return new Usage(Instant.now(), rollout.on(tenantId), e.planCode(), e.source(), e.limits().pieces(),
                    e.limits().users(), e.limits().locations(), pieces, users, locations, held == null ? 0 : held,
                    entitlementSettings.refusing());
        });
    }

    // ── Merchant 360 Billing tab (live) ──────────────────────────────────────────────────────────────────────────

    /** Ledger detail keys shown on the timeline; every other key (references, ids, …) is dropped. */
    static final Set<String> EVENT_DETAIL_KEYS = Set.of("plan_code", "interval", "plan_version", "period_start",
            "period_end", "amount_minor", "reason", "verify_result", "past_due_since", "downgrade_at", "trigger",
            "from_plan_code", "from_interval", "to_plan_code", "to_interval", "scheduled_plan_code",
            "scheduled_interval", "held_pieces", "deactivated_users", "archived_locations", "released_pieces",
            "reactivated_users", "unarchived_locations", "status", "kind", "dry_run", "scheduled_change",
            "trial_ends_at", "trial_end_reason", "days_left", "days_total", "credit_minor",
            // A5b — subscription actions on the merchant's behalf
            "days", "extension_days_total", "from", "to", "effective_at", "source", "was", "receipt_number",
            "admin_run_id");

    private static final ObjectMapper JSON = new ObjectMapper();

    @Transactional(readOnly = true)
    public Map<String, Object> detail(UUID tenantId) {
        requireContext(tenantId);
        jdbc.execute(AdminTenantLoop.STATEMENT_TIMEOUT_SQL);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("runningMode", settings.runningMode());
        out.put("core", readCore(tenantId));
        List<Integer> ext = jdbc.queryForList("SELECT trial_extension_days FROM billing_subscriptions WHERE tenant_id = ?",
                Integer.class, tenantId);
        out.put("trialExtensionDays", ext.isEmpty() ? 0 : ext.get(0));   // A5b
        out.put("usage", readUsage(tenantId));

        out.put("cards", jdbc.query("""
                SELECT brand, last4, mode, status, created_at, deleted_at FROM billing_payment_methods
                 WHERE tenant_id = ? ORDER BY created_at DESC LIMIT 20""", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            put(m, "brand", clip(rs.getString("brand"), 40));
            put(m, "last4", last4(rs.getString("last4")));
            m.put("mode", rs.getString("mode"));
            m.put("status", rs.getString("status"));
            m.put("addedAt", iso(rs.getTimestamp("created_at")));
            put(m, "deletedAt", iso(rs.getTimestamp("deleted_at")));
            return m;
        }, tenantId));

        out.put("periods", jdbc.query("""
                SELECT period_start, period_end, plan_code, interval, plan_version, amount_minor, status
                  FROM billing_periods WHERE tenant_id = ? ORDER BY period_start DESC LIMIT 24""", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("start", iso(rs.getTimestamp("period_start")));
            m.put("end", iso(rs.getTimestamp("period_end")));
            m.put("plan", rs.getString("plan_code"));
            m.put("interval", rs.getString("interval"));
            m.put("planVersion", rs.getInt("plan_version"));
            m.put("amountMinor", rs.getLong("amount_minor"));
            m.put("status", rs.getString("status"));
            return m;
        }, tenantId));

        out.put("attempts", jdbc.query("""
                SELECT kind, status, mode, amount_minor, currency, created_at, send_started_at, settled_at, settled_by,
                       response_code, last_failure_code, plan_code, interval, charged_back_at, chargeback_resolved_at
                  FROM billing_charge_attempts WHERE tenant_id = ? ORDER BY created_at DESC, id DESC LIMIT 50""",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("kind", rs.getString("kind"));
                    m.put("status", rs.getString("status"));
                    m.put("mode", rs.getString("mode"));
                    m.put("amountMinor", rs.getLong("amount_minor"));
                    m.put("currency", rs.getString("currency"));
                    m.put("createdAt", iso(rs.getTimestamp("created_at")));
                    put(m, "sentAt", iso(rs.getTimestamp("send_started_at")));
                    put(m, "settledAt", iso(rs.getTimestamp("settled_at")));
                    put(m, "settledBy", rs.getString("settled_by"));
                    put(m, "code", code(rs.getString("response_code")));
                    put(m, "failureCode", code(rs.getString("last_failure_code")));
                    put(m, "plan", rs.getString("plan_code"));
                    put(m, "interval", rs.getString("interval"));
                    put(m, "chargedBackAt", iso(rs.getTimestamp("charged_back_at")));
                    put(m, "chargebackResolvedAt", iso(rs.getTimestamp("chargeback_resolved_at")));
                    return m;
                }, tenantId));

        out.put("receipts", jdbc.query("""
                SELECT id, receipt_number, kind, mode, amount_minor, currency, paid_at, send_status, send_attempts, sent_at,
                       last_send_error
                  FROM billing_receipts WHERE tenant_id = ? ORDER BY issued_at DESC, id DESC LIMIT 50""", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getObject("id").toString());   // A5b — "Send a receipt copy" names it
            m.put("number", rs.getString("receipt_number"));
            m.put("kind", rs.getString("kind"));
            m.put("mode", rs.getString("mode"));
            m.put("amountMinor", rs.getLong("amount_minor"));
            m.put("currency", rs.getString("currency"));
            m.put("paidAt", iso(rs.getTimestamp("paid_at")));
            m.put("sendStatus", rs.getString("send_status"));
            m.put("sendAttempts", rs.getInt("send_attempts"));
            put(m, "sentAt", iso(rs.getTimestamp("sent_at")));
            put(m, "lastError", text(rs.getString("last_send_error")));
            return m;
        }, tenantId));

        out.put("notices", jdbc.query("""
                SELECT kind, notice_key, mode, send_status, send_attempts, recipients, created_at, sent_at,
                       last_send_error
                  FROM billing_notices WHERE tenant_id = ? ORDER BY created_at DESC, id DESC LIMIT 50""", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("kind", rs.getString("kind"));
            m.put("key", clip(rs.getString("notice_key"), 80));
            m.put("mode", rs.getString("mode"));
            m.put("sendStatus", rs.getString("send_status"));
            m.put("sendAttempts", rs.getInt("send_attempts"));
            put(m, "recipients", rs.getObject("recipients"));
            m.put("createdAt", iso(rs.getTimestamp("created_at")));
            put(m, "sentAt", iso(rs.getTimestamp("sent_at")));
            put(m, "lastError", text(rs.getString("last_send_error")));
            return m;
        }, tenantId));

        out.put("keepRuns", jdbc.query("""
                SELECT trigger, status, due_at, plan_code, plan_interval, held_pieces, deactivated_users,
                       archived_locations, released_pieces, reactivated_users, unarchived_locations, created_at, applied_at
                  FROM billing_keep_runs WHERE tenant_id = ? ORDER BY created_at DESC, id DESC LIMIT 20""", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("trigger", rs.getString("trigger"));
            m.put("status", rs.getString("status"));
            m.put("dueAt", iso(rs.getTimestamp("due_at")));
            m.put("plan", rs.getString("plan_code"));
            m.put("interval", rs.getString("plan_interval"));
            m.put("heldPieces", rs.getInt("held_pieces"));
            m.put("deactivatedUsers", rs.getInt("deactivated_users"));
            m.put("archivedLocations", rs.getInt("archived_locations"));
            m.put("releasedPieces", rs.getInt("released_pieces"));
            m.put("reactivatedUsers", rs.getInt("reactivated_users"));
            m.put("unarchivedLocations", rs.getInt("unarchived_locations"));
            m.put("createdAt", iso(rs.getTimestamp("created_at")));
            put(m, "appliedAt", iso(rs.getTimestamp("applied_at")));
            return m;
        }, tenantId));

        out.put("planHoldSyncs", jdbc.query("""
                SELECT status, reason, attempt_count, created_at, send_started_at, pushed_at, error,
                       jsonb_array_length(piece_ids) AS pieces
                  FROM plan_hold_shopify_syncs WHERE tenant_id = ? ORDER BY created_at DESC, id DESC LIMIT 20""",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("status", rs.getString("status"));
                    put(m, "reason", code(rs.getString("reason")));
                    m.put("attempts", rs.getInt("attempt_count"));
                    m.put("pieces", rs.getInt("pieces"));
                    m.put("createdAt", iso(rs.getTimestamp("created_at")));
                    put(m, "sentAt", iso(rs.getTimestamp("send_started_at")));
                    put(m, "pushedAt", iso(rs.getTimestamp("pushed_at")));
                    put(m, "error", text(rs.getString("error")));
                    return m;
                }, tenantId));

        out.put("webhooks", jdbc.query("""
                SELECT received_at, mode, event, status, amount_minor, currency, response_code, verify_result, verified_at
                  FROM billing_webhook_events WHERE tenant_id = ? ORDER BY received_at DESC, id DESC LIMIT 20""",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("receivedAt", iso(rs.getTimestamp("received_at")));
                    m.put("mode", rs.getString("mode"));
                    put(m, "event", code(rs.getString("event")));
                    m.put("status", code(rs.getString("status")));
                    put(m, "amountMinor", rs.getObject("amount_minor"));
                    put(m, "currency", code(rs.getString("currency")));
                    put(m, "code", code(rs.getString("response_code")));
                    m.put("verifyResult", rs.getString("verify_result"));
                    put(m, "verifiedAt", iso(rs.getTimestamp("verified_at")));
                    return m;
                }, tenantId));

        out.put("timeline", jdbc.query("""
                SELECT type, actor_type, reason, details::text AS details, created_at
                  FROM billing_events WHERE tenant_id = ? ORDER BY created_at DESC, id DESC LIMIT 100""", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("at", iso(rs.getTimestamp("created_at")));
            m.put("type", rs.getString("type"));
            m.put("actor", rs.getString("actor_type"));
            put(m, "reason", text(rs.getString("reason")));
            Map<String, Object> d = eventDetails(rs.getString("details"));
            if (!d.isEmpty()) m.put("details", d);
            return m;
        }, tenantId));
        return out;
    }

    /** Only {@link #EVENT_DETAIL_KEYS}, only scalar values, text scrubbed and cut. */
    static Map<String, Object> eventDetails(String json) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (json == null) return out;
        try {
            JsonNode n = JSON.readTree(json);
            n.fields().forEachRemaining(e -> {
                if (!EVENT_DETAIL_KEYS.contains(e.getKey())) return;
                JsonNode v = e.getValue();
                if (v.isNumber()) out.put(e.getKey(), v.numberValue());
                else if (v.isBoolean()) out.put(e.getKey(), v.booleanValue());
                else if (v.isTextual()) out.put(e.getKey(), clip(SnapshotErrorText.scrub(v.asText()), 60));
            });
        } catch (Exception e) {
            // unreadable details: show none
        }
        return out;
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────────────────────────────────

    private static void requireContext(UUID tenantId) {
        if (!tenantId.equals(TenantContext.get())) throw new IllegalStateException("tenant context mismatch");
    }

    /** A short code (Kashier response code, skip reason, status): scrubbed, ≤ 40 chars. */
    static String code(String s) {
        return clip(SnapshotErrorText.scrub(s), 40);
    }

    /** A longer error text (send / sync errors): scrubbed, ≤ 120 chars. */
    static String text(String s) {
        return clip(SnapshotErrorText.scrub(s), 120);
    }

    static String clip(String s, int max) {
        if (s == null) return null;
        return s.length() > max ? s.substring(0, max) : s;
    }

    /** Exactly four digits, else nothing (never more of a card number than its last 4). */
    static String last4(String s) {
        return s != null && s.matches("^[0-9]{4}$") ? s : null;
    }

    private static Instant ts(ResultSet rs, String col) throws SQLException {
        Timestamp t = rs.getTimestamp(col);
        return t == null ? null : t.toInstant();
    }

    private static String iso(Timestamp t) {
        return t == null ? null : t.toInstant().toString();
    }

    private static List<String> strings(Array a) throws SQLException {
        if (a == null) return List.of();
        Object[] arr = (Object[]) a.getArray();
        List<String> out = new ArrayList<>();
        for (Object o : arr) if (o != null) out.add(o.toString());
        return out;
    }

    private static void put(Map<String, Object> m, String k, Object v) {
        if (v != null) m.put(k, v);
    }
}
