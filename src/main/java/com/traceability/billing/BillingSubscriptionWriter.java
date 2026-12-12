package com.traceability.billing;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.UUID;

/**
 * Kashier billing — the ONLY writer of {@code billing_subscriptions} (V251). Every INSERT / UPDATE of that table
 * lives in this class; {@code BillingSchemaTest.w1} scans src/main/java and fails on a write anywhere else.
 *
 * <p>Not a bean: built from the caller's JdbcTemplate so it joins the caller's transaction and runs as app_user
 * under RLS (the ReturnRequestLifecycle pattern).
 */
public final class BillingSubscriptionWriter {

    private final JdbcTemplate jdbc;

    public BillingSubscriptionWriter(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The plan a subscription is on. */
    public record Plan(String code, String interval, int version) {}

    /**
     * S4 — the first paid period starts: the tenant's subscription becomes {@code active} on {@code plan}, in
     * {@code mode} (the Kashier mode of the card that paid — S5 renews only rows of the running mode), for
     * [{@code periodStart}, {@code periodEnd}). Allowed only from no row, {@code free} or {@code trialing} (the rest
     * of a trial is dropped). Clears trial, cancel and schedule fields.
     *
     * @return the subscription id, or null when the tenant is already active / past_due (nothing written).
     */
    public UUID activateFirstPaid(UUID tenantId, Plan plan, String mode, java.time.OffsetDateTime periodStart,
                                  java.time.OffsetDateTime periodEnd) {
        if (!"test".equals(mode) && !"live".equals(mode)) throw new IllegalArgumentException("mode must be test or live");
        List<UUID> ids = jdbc.queryForList("""
                INSERT INTO billing_subscriptions
                    (tenant_id, state, plan_code, interval, plan_version, mode, current_period_start, current_period_end,
                     anchor_at)
                VALUES (?, 'active', ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (tenant_id) DO UPDATE
                   SET state = 'active', plan_code = EXCLUDED.plan_code, interval = EXCLUDED.interval,
                       plan_version = EXCLUDED.plan_version, mode = EXCLUDED.mode,
                       current_period_start = EXCLUDED.current_period_start,
                       current_period_end = EXCLUDED.current_period_end, anchor_at = EXCLUDED.anchor_at,
                       trial_ends_at = NULL, cancel_at_period_end = false, scheduled_plan_code = NULL,
                       scheduled_interval = NULL, scheduled_plan_version = NULL, scheduled_at = NULL,
                       scheduled_by = NULL, past_due_since = NULL,
                       trial_ended_at = CASE WHEN billing_subscriptions.state = 'trialing' THEN now()
                                             ELSE billing_subscriptions.trial_ended_at END,
                       trial_end_reason = CASE WHEN billing_subscriptions.state = 'trialing' THEN 'paid'
                                               ELSE billing_subscriptions.trial_end_reason END,
                       keep_required_at = NULL, keep_required_source = NULL, updated_at = now()
                 WHERE billing_subscriptions.state IN ('free', 'trialing')
                RETURNING id
                """, UUID.class, tenantId, plan.code(), plan.interval(), plan.version(), mode, periodStart, periodEnd,
                periodStart);
        return ids.isEmpty() ? null : ids.get(0);
    }

    /**
     * S5 — a renewal was paid: the period that started at {@code expectedEnd} and ends at {@code newEnd} becomes
     * current. Guarded: only an {@code active} subscription whose current period still ends at {@code expectedEnd}
     * moves (a re-run, or a row someone changed meanwhile, changes nothing). The anchor is never moved (only filled
     * from the old period start when an older row has none).
     *
     * @return true when the row moved.
     */
    public boolean advanceRenewal(UUID tenantId, UUID subscriptionId, java.time.OffsetDateTime expectedEnd,
                                  java.time.OffsetDateTime newEnd) {
        return jdbc.update("""
                UPDATE billing_subscriptions
                   SET anchor_at = COALESCE(anchor_at, current_period_start),
                       current_period_start = current_period_end, current_period_end = ?, updated_at = now()
                 WHERE id = ? AND tenant_id = ? AND state = 'active' AND current_period_end = ?
                """, newEnd, subscriptionId, tenantId, expectedEnd) == 1;
    }

    /**
     * S5 — a renewal was declined (a card problem): {@code active} → {@code past_due} with {@code past_due_since}.
     * Nothing else (S6 owns what happens next). Guarded on the period that was charged.
     *
     * @return true when the row moved.
     */
    public boolean markPastDue(UUID tenantId, UUID subscriptionId, java.time.OffsetDateTime expectedEnd) {
        return jdbc.update("""
                UPDATE billing_subscriptions
                   SET state = 'past_due', past_due_since = now(), updated_at = now()
                 WHERE id = ? AND tenant_id = ? AND state = 'active' AND current_period_end = ?
                """, subscriptionId, tenantId, expectedEnd) == 1;
    }

    /**
     * S6a — the declined period was paid after all ("Pay now" on the saved card, or "Use another card"):
     * {@code past_due} → {@code active}, and the period that started at {@code expectedEnd} and ends at {@code newEnd}
     * becomes current. Guarded on the period that was declined; the anchor never moves.
     *
     * @return true when the row moved.
     */
    public boolean recoverFromPastDue(UUID tenantId, UUID subscriptionId, java.time.OffsetDateTime expectedEnd,
                                      java.time.OffsetDateTime newEnd) {
        return jdbc.update("""
                UPDATE billing_subscriptions
                   SET state = 'active', past_due_since = NULL,
                       anchor_at = COALESCE(anchor_at, current_period_start),
                       current_period_start = current_period_end, current_period_end = ?, updated_at = now()
                 WHERE id = ? AND tenant_id = ? AND state = 'past_due' AND current_period_end = ?
                """, newEnd, subscriptionId, tenantId, expectedEnd) == 1;
    }

    /**
     * S6a — ops recorded a chargeback on a payment: {@code active} → {@code past_due} (no period guard — the money of
     * the current period came back). The 03:00 job then moves it to Free like any failed payment.
     *
     * @return true when the row moved.
     */
    public boolean markPastDueChargeback(UUID tenantId, UUID subscriptionId) {
        return jdbc.update("""
                UPDATE billing_subscriptions
                   SET state = 'past_due', past_due_since = now(), updated_at = now()
                 WHERE id = ? AND tenant_id = ? AND state = 'active'
                """, subscriptionId, tenantId) == 1;
    }

    // ── S7a — plan changes ─────────────────────────────────────────────────────

    /**
     * S7a — a paid (or free, under 5 EGP) upgrade inside the current period: {@code from} → {@code to}, same interval,
     * same period, same anchor. Guarded: only an {@code active} subscription still on {@code from} whose current period
     * still ends at {@code expectedEnd}. Any scheduled change or cancel is cleared (an upgrade supersedes it).
     *
     * @return true when the row moved.
     */
    public boolean applyUpgrade(UUID tenantId, UUID subscriptionId, Plan from, Plan to,
                                java.time.OffsetDateTime expectedEnd) {
        return jdbc.update("""
                UPDATE billing_subscriptions
                   SET plan_code = ?, interval = ?, plan_version = ?,
                       cancel_at_period_end = false, cancel_requested_at = NULL, cancel_requested_by = NULL,
                       cancel_source = NULL, scheduled_plan_code = NULL, scheduled_interval = NULL,
                       scheduled_plan_version = NULL, scheduled_at = NULL, scheduled_by = NULL,
                       keep_required_at = NULL, keep_required_source = NULL, updated_at = now()
                 WHERE id = ? AND tenant_id = ? AND state = 'active' AND plan_code = ? AND interval = ?
                   AND plan_version = ? AND current_period_end = ?
                """, to.code(), to.interval(), to.version(), subscriptionId, tenantId, from.code(), from.interval(),
                from.version(), expectedEnd) == 1;
    }

    /**
     * S7a — a paid monthly → yearly upgrade: a NEW yearly cycle starts at {@code newStart} (the anchor moves there), the
     * plan becomes {@code to}. Guarded like {@link #applyUpgrade}; clears any schedule / cancel.
     *
     * @return true when the row moved.
     */
    public boolean applyIntervalUpgrade(UUID tenantId, UUID subscriptionId, Plan from, Plan to,
                                        java.time.OffsetDateTime expectedEnd, java.time.OffsetDateTime newStart,
                                        java.time.OffsetDateTime newEnd) {
        return jdbc.update("""
                UPDATE billing_subscriptions
                   SET plan_code = ?, interval = ?, plan_version = ?, anchor_at = ?, current_period_start = ?,
                       current_period_end = ?,
                       cancel_at_period_end = false, cancel_requested_at = NULL, cancel_requested_by = NULL,
                       cancel_source = NULL, scheduled_plan_code = NULL, scheduled_interval = NULL,
                       scheduled_plan_version = NULL, scheduled_at = NULL, scheduled_by = NULL,
                       keep_required_at = NULL, keep_required_source = NULL, updated_at = now()
                 WHERE id = ? AND tenant_id = ? AND state = 'active' AND plan_code = ? AND interval = ?
                   AND plan_version = ? AND current_period_end = ?
                """, to.code(), to.interval(), to.version(), newStart, newStart, newEnd, subscriptionId, tenantId,
                from.code(), from.interval(), from.version(), expectedEnd) == 1;
    }

    /**
     * S7a — schedules a downgrade / interval change for the end of the current period, at the FROZEN version
     * {@code to}. Only an {@code active} subscription; replaces an earlier schedule and clears a cancel.
     *
     * @return true when the row moved.
     */
    public boolean scheduleChange(UUID tenantId, UUID subscriptionId, Plan to, UUID actorUserId) {
        return jdbc.update("""
                UPDATE billing_subscriptions
                   SET scheduled_plan_code = ?, scheduled_interval = ?, scheduled_plan_version = ?, scheduled_at = now(),
                       scheduled_by = ?, cancel_at_period_end = false, cancel_requested_at = NULL,
                       cancel_requested_by = NULL, cancel_source = NULL, updated_at = now()
                 WHERE id = ? AND tenant_id = ? AND state = 'active'
                """, to.code(), to.interval(), to.version(), actorUserId, subscriptionId, tenantId) == 1;
    }

    /**
     * S7a — cancel at the end of the paid period (→ Free then, no charge, no refund). Only an {@code active}
     * subscription; clears a scheduled change. {@code source}: 'owner' | 'shopify_uninstall' | 'admin' (A5b).
     *
     * @return true when the row moved (false when not active, or already cancelled).
     */
    public boolean scheduleCancel(UUID tenantId, UUID subscriptionId, String source, UUID actorUserId) {
        return jdbc.update("""
                UPDATE billing_subscriptions
                   SET cancel_at_period_end = true, cancel_requested_at = now(), cancel_requested_by = ?,
                       cancel_source = ?, scheduled_plan_code = NULL, scheduled_interval = NULL,
                       scheduled_plan_version = NULL, scheduled_at = NULL, scheduled_by = NULL, updated_at = now()
                 WHERE id = ? AND tenant_id = ? AND state = 'active' AND NOT cancel_at_period_end
                """, actorUserId, source, subscriptionId, tenantId) == 1;
    }

    /**
     * S7a — "Undo": drops the scheduled change or cancel of an {@code active} subscription.
     *
     * @return true when something was cleared.
     */
    public boolean clearSchedule(UUID tenantId, UUID subscriptionId) {
        return jdbc.update("""
                UPDATE billing_subscriptions
                   SET cancel_at_period_end = false, cancel_requested_at = NULL, cancel_requested_by = NULL,
                       cancel_source = NULL, scheduled_plan_code = NULL, scheduled_interval = NULL,
                       scheduled_plan_version = NULL, scheduled_at = NULL, scheduled_by = NULL, updated_at = now()
                 WHERE id = ? AND tenant_id = ? AND state = 'active'
                   AND (cancel_at_period_end OR scheduled_plan_code IS NOT NULL)
                """, subscriptionId, tenantId) == 1;
    }

    /**
     * A5b — the admin's "Undo cancel": drops a scheduled CANCEL of an {@code active} subscription whose period hasn't
     * ended yet. Never touches a scheduled plan change (that is a different thing to undo).
     *
     * @return true when a cancel was cleared.
     */
    public boolean clearCancel(UUID tenantId, UUID subscriptionId) {
        return jdbc.update("""
                UPDATE billing_subscriptions
                   SET cancel_at_period_end = false, cancel_requested_at = NULL, cancel_requested_by = NULL,
                       cancel_source = NULL, updated_at = now()
                 WHERE id = ? AND tenant_id = ? AND state = 'active' AND cancel_at_period_end
                   AND current_period_end > now()
                """, subscriptionId, tenantId) == 1;
    }

    /**
     * S7a — a cancelled subscription reached the end of its paid period: {@code active} + {@code cancel_at_period_end}
     * → Free. Guarded on the period end the job decided on, and on that end having passed (never mid-period). No
     * charge was made for the next period.
     *
     * @return true when the row moved.
     */
    public boolean endAtPeriodEnd(UUID tenantId, UUID subscriptionId, java.time.OffsetDateTime expectedEnd) {
        return jdbc.update("""
                UPDATE billing_subscriptions
                   SET state = 'free', plan_code = 'free', interval = 'month',
                       plan_version = (SELECT max(version) FROM billing_plans WHERE code = 'free' AND interval = 'month'),
                       mode = NULL, current_period_start = NULL, current_period_end = NULL, trial_ends_at = NULL,
                       cancel_at_period_end = false, scheduled_plan_code = NULL, scheduled_interval = NULL,
                       scheduled_plan_version = NULL, scheduled_at = NULL, scheduled_by = NULL,
                       downgraded_at = now(), keep_required_at = NULL, keep_required_source = NULL, updated_at = now()
                 WHERE id = ? AND tenant_id = ? AND state = 'active' AND cancel_at_period_end
                   AND current_period_end = ? AND current_period_end <= now()
                """, subscriptionId, tenantId, expectedEnd) == 1;
    }

    /**
     * S7a — after a renewal (or a past_due recovery) moved the subscription onto the period starting at
     * {@code periodStart}: when that period was billed on another plan (a scheduled change), the subscription takes the
     * period's plan; the anchor moves to the period start when the interval changes. Clears the schedule. Same
     * transaction as the advance. No-op when the period is on the subscription's own plan.
     *
     * @return true when the plan changed.
     */
    public boolean switchToPeriodPlan(UUID tenantId, UUID subscriptionId, java.time.OffsetDateTime periodStart) {
        return jdbc.update("""
                UPDATE billing_subscriptions s
                   SET plan_code = p.plan_code, interval = p.interval, plan_version = p.plan_version,
                       anchor_at = CASE WHEN p.interval <> s.interval THEN p.period_start ELSE s.anchor_at END,
                       scheduled_plan_code = NULL, scheduled_interval = NULL, scheduled_plan_version = NULL,
                       scheduled_at = NULL, scheduled_by = NULL,
                       keep_required_at = NULL, keep_required_source = NULL, updated_at = now()
                  FROM billing_periods p
                 WHERE s.id = ? AND s.tenant_id = ? AND s.state = 'active'
                   AND p.subscription_id = s.id AND p.tenant_id = s.tenant_id AND p.period_start = ?
                   AND s.current_period_start = p.period_start
                   AND (p.plan_code, p.interval, p.plan_version) IS DISTINCT FROM (s.plan_code, s.interval, s.plan_version)
                """, subscriptionId, tenantId, periodStart) == 1;
    }

    /**
     * S7a — ops "close billing" (account deletion): any trialing / active / past_due subscription → Free NOW. No
     * refund. Everything periodic is cleared.
     *
     * @return true when the row moved.
     */
    public boolean closeToFree(UUID tenantId, UUID subscriptionId) {
        return jdbc.update("""
                UPDATE billing_subscriptions
                   SET state = 'free', plan_code = 'free', interval = 'month',
                       plan_version = (SELECT max(version) FROM billing_plans WHERE code = 'free' AND interval = 'month'),
                       mode = NULL, current_period_start = NULL, current_period_end = NULL, trial_ends_at = NULL,
                       cancel_at_period_end = false, cancel_requested_at = NULL, cancel_requested_by = NULL,
                       cancel_source = NULL, scheduled_plan_code = NULL, scheduled_interval = NULL,
                       scheduled_plan_version = NULL, scheduled_at = NULL, scheduled_by = NULL, past_due_since = NULL,
                       trial_ended_at = CASE WHEN state = 'trialing' THEN now() ELSE trial_ended_at END,
                       trial_end_reason = CASE WHEN state = 'trialing' THEN 'closed' ELSE trial_end_reason END,
                       downgraded_at = now(), keep_required_at = NULL, keep_required_source = NULL, updated_at = now()
                 WHERE id = ? AND tenant_id = ? AND state IN ('trialing', 'active', 'past_due')
                """, subscriptionId, tenantId) == 1;
    }

    /**
     * S6a — the 03:00 job: a {@code past_due} subscription moves to the Free plan (its latest free version). Guarded on
     * the {@code past_due_since} the job decided on (a recovery or a new decline meanwhile changes nothing). Periods,
     * mode, trial, cancel and schedule fields are cleared; the anchor is kept for history only (a later checkout sets a
     * new one). Nothing else of the tenant is touched.
     *
     * @return true when the row moved.
     */
    public boolean moveToFree(UUID tenantId, UUID subscriptionId, java.time.OffsetDateTime expectedPastDueSince) {
        return jdbc.update("""
                UPDATE billing_subscriptions
                   SET state = 'free', plan_code = 'free', interval = 'month',
                       plan_version = (SELECT max(version) FROM billing_plans WHERE code = 'free' AND interval = 'month'),
                       mode = NULL, current_period_start = NULL, current_period_end = NULL, trial_ends_at = NULL,
                       cancel_at_period_end = false, scheduled_plan_code = NULL, scheduled_interval = NULL,
                       scheduled_plan_version = NULL, scheduled_at = NULL, scheduled_by = NULL,
                       past_due_since = NULL, downgraded_at = now(),
                       keep_required_at = NULL, keep_required_source = NULL, updated_at = now()
                 WHERE id = ? AND tenant_id = ? AND state = 'past_due' AND past_due_since = ?
                """, subscriptionId, tenantId, expectedPastDueSince) == 1;
    }

    // ── S8 — the free trial ────────────────────────────────────────────────────

    /**
     * S8 — a new tenant's trial: {@code trialing} on the latest active Max (monthly) version, ending at
     * {@code trialEndsAt} ({@link BillingLaunch#trialEndsAt} — the caller never computes it another way). Only when
     * the tenant has no subscription row yet (a second call, or a tenant that already has a row, changes nothing).
     *
     * @return the subscription id, or null when nothing was written.
     */
    public UUID startTrial(UUID tenantId, java.time.Instant trialEndsAt) {
        List<UUID> ids = jdbc.queryForList("""
                INSERT INTO billing_subscriptions (tenant_id, state, plan_code, interval, plan_version, trial_started_at,
                                                   trial_ends_at)
                SELECT ?, 'trialing', 'max', 'month', max(version), now(), ?
                  FROM billing_plans WHERE code = 'max' AND interval = 'month' AND active
                HAVING max(version) IS NOT NULL
                ON CONFLICT (tenant_id) DO NOTHING
                RETURNING id
                """, UUID.class, tenantId, java.sql.Timestamp.from(trialEndsAt));
        return ids.isEmpty() ? null : ids.get(0);
    }

    /**
     * S8 — the trial reached its end without a payment: {@code trialing} → Free (latest free version). Guarded on the
     * end the job decided on and on that end having passed (never early). {@code trial_end_reason = 'expired'}.
     *
     * @return true when the row moved.
     */
    public boolean endTrial(UUID tenantId, UUID subscriptionId, java.time.Instant expectedTrialEndsAt) {
        return jdbc.update("""
                UPDATE billing_subscriptions
                   SET state = 'free', plan_code = 'free', interval = 'month',
                       plan_version = (SELECT max(version) FROM billing_plans WHERE code = 'free' AND interval = 'month'),
                       mode = NULL, current_period_start = NULL, current_period_end = NULL, trial_ends_at = NULL,
                       trial_ended_at = now(), trial_end_reason = 'expired',
                       cancel_at_period_end = false, scheduled_plan_code = NULL, scheduled_interval = NULL,
                       scheduled_plan_version = NULL, scheduled_at = NULL, scheduled_by = NULL,
                       downgraded_at = now(), updated_at = now()
                 WHERE id = ? AND tenant_id = ? AND state = 'trialing' AND trial_ends_at = ? AND trial_ends_at <= now()
                """, subscriptionId, tenantId, java.sql.Timestamp.from(expectedTrialEndsAt)) == 1;
    }

    /**
     * S8 — the tenant's Shopify shop already had a trial (another tenant's claim): {@code trialing} → Free NOW,
     * {@code trial_end_reason = 'shop_already_claimed'}.
     *
     * @return true when the row moved.
     */
    public boolean forfeitTrial(UUID tenantId) {
        return jdbc.update("""
                UPDATE billing_subscriptions
                   SET state = 'free', plan_code = 'free', interval = 'month',
                       plan_version = (SELECT max(version) FROM billing_plans WHERE code = 'free' AND interval = 'month'),
                       mode = NULL, current_period_start = NULL, current_period_end = NULL, trial_ends_at = NULL,
                       trial_ended_at = now(), trial_end_reason = 'shop_already_claimed',
                       cancel_at_period_end = false, scheduled_plan_code = NULL, scheduled_interval = NULL,
                       scheduled_plan_version = NULL, scheduled_at = NULL, scheduled_by = NULL,
                       downgraded_at = now(), updated_at = now()
                 WHERE tenant_id = ? AND state = 'trialing'
                """, tenantId) == 1;
    }

    /**
     * S8 (decision 5) — a tenant with NO subscription row reached its paid start date: a {@code free} row (latest free
     * version) so it is on Free like a tenant whose trial ended. Only when there is no row.
     *
     * @return the new subscription id, or null when the tenant already has a row.
     */
    public UUID startFreeAtPaidStart(UUID tenantId) {
        List<UUID> ids = jdbc.queryForList("""
                INSERT INTO billing_subscriptions (tenant_id, state, plan_code, interval, plan_version, downgraded_at)
                SELECT ?, 'free', 'free', 'month', max(version), now()
                  FROM billing_plans WHERE code = 'free' AND interval = 'month'
                HAVING max(version) IS NOT NULL
                ON CONFLICT (tenant_id) DO NOTHING
                RETURNING id
                """, UUID.class, tenantId);
        return ids.isEmpty() ? null : ids.get(0);
    }

    // ── Super admin A5b — trial extensions ─────────────────────────────────────

    /**
     * A5b — an admin extended (or undid the latest extension of) a running trial: {@code trial_ends_at} moves to
     * {@code newEnd} (= {@link BillingLaunch#trialEndsAt} with {@code totalDays} — the caller never computes it another
     * way) and the stored extension days follow. Guarded: only a {@code trialing} row still ending at
     * {@code expectedEnd}, both ends still ahead (an ended trial is never restarted or cut short to the past).
     *
     * @return true when the row moved.
     */
    public boolean setTrialExtension(UUID tenantId, UUID subscriptionId, java.time.Instant expectedEnd,
                                     java.time.Instant newEnd, int totalDays, Integer lastDays) {
        return jdbc.update("""
                UPDATE billing_subscriptions
                   SET trial_ends_at = ?, trial_extension_days = ?, trial_extension_last_days = ?, updated_at = now()
                 WHERE id = ? AND tenant_id = ? AND state = 'trialing' AND trial_ends_at = ?
                   AND trial_ends_at > now() AND ?::timestamptz > now()
                """, java.sql.Timestamp.from(newEnd), totalDays, lastDays, subscriptionId, tenantId,
                java.sql.Timestamp.from(expectedEnd), java.sql.Timestamp.from(newEnd)) == 1;
    }

    // ── Test-mode tools (billing.testtools, TRACED_BILLING_TEST_TOOLS_ENABLED) ──────────────────────────────────────
    // Each changes ONLY a test-mode row (mode = 'test' in the WHERE, or a trial — which has no mode) and only the row
    // the tool read (guarded on the value it saw). The tools refuse in live Kashier mode before they get here.

    /**
     * Test tool X2 — re-anchors an {@code active} TEST subscription so its current period ends at {@code newEnd}; the
     * next cycle starts there ({@code anchor_at = newEnd}, so BillingPeriods' next boundary is one interval later).
     *
     * @return true when the row moved.
     */
    public boolean testReanchor(UUID tenantId, UUID subscriptionId, java.time.OffsetDateTime expectedEnd,
                                java.time.OffsetDateTime periodStart, java.time.OffsetDateTime newEnd) {
        return jdbc.update("""
                UPDATE billing_subscriptions
                   SET anchor_at = ?, current_period_start = ?, current_period_end = ?, updated_at = now()
                 WHERE id = ? AND tenant_id = ? AND state = 'active' AND mode = 'test' AND current_period_end = ?
                """, newEnd, periodStart, newEnd, subscriptionId, tenantId, expectedEnd) == 1;
    }

    /**
     * Paid plan gate (2026-12-10) — the store's usage doesn't fit its paid plan: the gate opens for it (FreeGates).
     * {@code source} activation (PaidPlanFit, right after a first payment / upgrade in the same transaction) or ops.
     * Only an {@code active} / {@code past_due} row; a mark already there keeps its time (the gate's key).
     *
     * @return true when the row changed.
     */
    public boolean markKeepRequired(UUID tenantId, String source) {
        if (!"activation".equals(source) && !"ops".equals(source)) throw new IllegalArgumentException("source");
        return jdbc.update("""
                UPDATE billing_subscriptions SET keep_required_at = now(), keep_required_source = ?, updated_at = now()
                 WHERE tenant_id = ? AND state IN ('active', 'past_due') AND keep_required_at IS NULL
                """, source, tenantId) == 1;
    }

    /** Paid plan gate — takes the keep-required mark off (ops). @return true when the row changed. */
    public boolean clearKeepRequired(UUID tenantId) {
        return jdbc.update("""
                UPDATE billing_subscriptions SET
                keep_required_at = NULL, keep_required_source = NULL, updated_at = now()
                 WHERE tenant_id = ? AND keep_required_at IS NOT NULL
                """, tenantId) == 1;
    }

    /** Test tool X3 — moves {@code past_due_since} of a {@code past_due} TEST subscription. */
    public boolean testSetPastDueSince(UUID tenantId, UUID subscriptionId, java.time.OffsetDateTime expectedSince,
                                       java.time.OffsetDateTime newSince) {
        return jdbc.update("""
                UPDATE billing_subscriptions SET past_due_since = ?, updated_at = now()
                 WHERE id = ? AND tenant_id = ? AND state = 'past_due' AND mode = 'test' AND past_due_since = ?
                """, newSince, subscriptionId, tenantId, expectedSince) == 1;
    }

    /** Test tool X3 — moves {@code trial_ends_at} of a {@code trialing} subscription (a trial has no mode). */
    public boolean testSetTrialEnd(UUID tenantId, UUID subscriptionId, java.time.Instant expectedEnd,
                                   java.time.Instant newEnd) {
        return jdbc.update("""
                UPDATE billing_subscriptions SET trial_ends_at = ?, updated_at = now()
                 WHERE id = ? AND tenant_id = ? AND state = 'trialing' AND mode IS NULL AND trial_ends_at = ?
                """, java.sql.Timestamp.from(newEnd), subscriptionId, tenantId,
                java.sql.Timestamp.from(expectedEnd)) == 1;
    }
}
