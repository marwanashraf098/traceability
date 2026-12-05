package com.traceability.billing.testtools;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.traceability.billing.BillingCardCipher;
import com.traceability.billing.BillingPeriods;
import com.traceability.billing.BillingRollout;
import com.traceability.billing.BillingSubscriptionWriter;
import com.traceability.billing.checkout.BillingKashier;
import com.traceability.billing.entitlements.PlanLimitNotices;
import com.traceability.billing.kashier.KashierClient;
import com.traceability.billing.kashier.KashierMode;
import com.traceability.billing.kashier.KashierProvider;
import com.traceability.billing.recovery.BillingCardExpiryJob;
import com.traceability.billing.recovery.BillingDowngrade;
import com.traceability.billing.recovery.BillingNotices;
import com.traceability.billing.recovery.BillingRecoverySettings;
import com.traceability.billing.trial.BillingTrialReminderService;
import com.traceability.tenancy.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.flyway.FlywayDataSource;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Billing test tools X1–X4 — Kashier TEST mode only, for test tenants in the rollout list; makes the end-to-end test
 * (docs/runbooks/billing-test-mode-e2e.md) possible without waiting for real dates or a declining card.
 *
 * <p>Every tool, in this order, before it changes anything:
 * <ol>
 *   <li>{@link BillingTestToolsSettings#enabled()} — else 404 (the off filter answers first, before the body);</li>
 *   <li>the RUNNING Kashier mode is TEST — else 409 {@code LIVE_MODE_REFUSED}, before any database or Kashier work
 *       (no Kashier configured → 409 {@code KASHIER_OFF});</li>
 *   <li>{@link BillingRollout#on} for the tenant (under its own RLS; demo / review never) — else 409
 *       {@code NOT_IN_ROLLOUT};</li>
 *   <li>no {@code mode = 'live'} row of the tenant in billing_subscriptions / billing_payment_methods /
 *       billing_customers / billing_charge_attempts — else 409 {@code LIVE_SUBSCRIPTION_REFUSED}.</li>
 * </ol>
 * A dry run (no {@code apply: true}) checks everything and writes nothing. An applied tool writes ONE
 * {@code billing_events} row (actor {@code ops}, type {@code test_tool_<name>}; never a token). Subscription changes go
 * only through {@link BillingSubscriptionWriter}. No Shopify write, ever.
 */
@Service
public class BillingTestTools {

    private static final Logger log = LoggerFactory.getLogger(BillingTestTools.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    static final int MAX_DAYS = 60;

    public record Result(HttpStatus status, Map<String, Object> body) {
        static Result refused(HttpStatus status, String code) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("code", code);
            return new Result(status, m);
        }

        boolean ok() {
            return status.is2xxSuccessful();
        }
    }

    private final BillingTestToolsSettings settings;
    private final KashierProvider provider;
    private final BillingRollout rollout;
    private final BillingCardCipher cipher;
    private final BillingKashier kashier;
    private final BillingRecoverySettings recovery;
    private final BillingTrialReminderService trialReminders;
    private final BillingCardExpiryJob cardExpiry;
    private final PlanLimitNotices planLimitNotices;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    public BillingTestTools(BillingTestToolsSettings settings, KashierProvider provider, BillingRollout rollout,
                            BillingCardCipher cipher, BillingKashier kashier, BillingRecoverySettings recovery,
                            BillingTrialReminderService trialReminders, BillingNotices notices,
                            @FlywayDataSource DataSource ownerDs, PlanLimitNotices planLimitNotices, JdbcTemplate jdbc,
                            PlatformTransactionManager txm) {
        this.settings = settings;
        this.provider = provider;
        this.rollout = rollout;
        this.cipher = cipher;
        this.kashier = kashier;
        this.recovery = recovery;
        this.trialReminders = trialReminders;
        // Our own instance (the job's bean exists only with the JobRunr server on): only its per-tenant step
        // scanTenant() is used — app_user + RLS under runAs. The owner pool is needed by its constructor for the
        // cross-tenant scan(), which the tools never call.
        this.cardExpiry = new BillingCardExpiryJob(provider, rollout, recovery, notices, ownerDs, jdbc, txm);
        this.planLimitNotices = planLimitNotices;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txm);
    }

    // ── the gate ────────────────────────────────────────────────────────────────

    /** Null when the tool may go on; else the refusal. Steps 1–2 touch nothing; 3–4 read under the tenant's RLS. */
    Result gate(UUID tenantId) {
        if (!settings.enabled()) return Result.refused(HttpStatus.NOT_FOUND, "NOT_FOUND");
        if (!provider.available()) return Result.refused(HttpStatus.CONFLICT, "KASHIER_OFF");
        if (provider.config().mode() != KashierMode.TEST) return Result.refused(HttpStatus.CONFLICT, "LIVE_MODE_REFUSED");
        if (tenantId == null) return Result.refused(HttpStatus.BAD_REQUEST, "TENANT_ID_REQUIRED");
        String refusal = inTenant(tenantId, () -> {
            if (!rollout.on(tenantId)) return "NOT_IN_ROLLOUT";
            Long live = jdbc.queryForObject("""
                    SELECT (SELECT count(*) FROM billing_subscriptions WHERE tenant_id = ? AND mode = 'live')
                         + (SELECT count(*) FROM billing_payment_methods WHERE tenant_id = ? AND mode = 'live')
                         + (SELECT count(*) FROM billing_customers WHERE tenant_id = ? AND mode = 'live')
                         + (SELECT count(*) FROM billing_charge_attempts WHERE tenant_id = ? AND mode = 'live')
                    """, Long.class, tenantId, tenantId, tenantId, tenantId);
            return live != null && live > 0 ? "LIVE_SUBSCRIPTION_REFUSED" : null;
        });
        return refusal == null ? null : Result.refused(HttpStatus.CONFLICT, refusal);
    }

    // ── X1 delete-card-token ────────────────────────────────────────────────────

    private record Card(UUID id, String tokenEncrypted, String customerReference, String last4, UUID subscriptionId) {}

    /**
     * X1 — deletes the active TEST card's token at Kashier (one call, no transaction open) and leaves the payment
     * method ACTIVE, so the next charge on it is declined (invalid_card). Refused while an attempt is in flight.
     */
    public Result deleteCardToken(UUID tenantId, boolean apply) {
        Result g = gate(tenantId);
        if (g != null) return g;
        Object loaded = inTenant(tenantId, () -> {
            if (inFlight(tenantId)) return Result.refused(HttpStatus.CONFLICT, "ATTEMPT_IN_FLIGHT");
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    SELECT m.id, m.card_token_encrypted, m.last4, c.customer_reference,
                           (SELECT s.id FROM billing_subscriptions s WHERE s.tenant_id = m.tenant_id) AS sub_id
                      FROM billing_payment_methods m
                      LEFT JOIN billing_customers c ON c.tenant_id = m.tenant_id AND c.mode = m.mode
                     WHERE m.tenant_id = ? AND m.mode = 'test' AND m.status = 'active'
                    """, tenantId);
            if (rows.size() != 1) return Result.refused(HttpStatus.CONFLICT, "NO_ACTIVE_TEST_CARD");
            Map<String, Object> r = rows.get(0);
            if (r.get("customer_reference") == null) return Result.refused(HttpStatus.CONFLICT, "NO_CUSTOMER_REFERENCE");
            return new Card((UUID) r.get("id"), (String) r.get("card_token_encrypted"),
                    (String) r.get("customer_reference"), (String) r.get("last4"), (UUID) r.get("sub_id"));
        });
        if (loaded instanceof Result r) return r;
        Card card = (Card) loaded;
        Map<String, Object> out = base(tenantId, apply);
        out.put("paymentMethodId", card.id().toString());
        if (card.last4() != null) out.put("last4", card.last4());
        if (!apply) {
            out.put("wouldDo", "delete the card token at Kashier; the payment method stays active");
            return new Result(HttpStatus.OK, out);
        }

        String outcome;
        int httpStatus = 0;
        String code = null;
        try {
            String token = cipher.decryptCardToken(tenantId, card.id(), "test", card.tokenEncrypted());
            KashierClient.DeleteResult r = kashier.deleteToken(token, card.customerReference());   // no tx open
            outcome = r == null ? "NO_RESULT" : r.outcome().name();
            if (r != null) {
                httpStatus = r.httpStatus();
                code = r.code();
            }
        } catch (RuntimeException e) {
            outcome = "ERROR_" + e.getClass().getSimpleName();
        }
        ObjectNode d = JSON.createObjectNode();
        d.put("payment_method_id", card.id().toString());
        d.put("outcome", outcome);
        if (httpStatus > 0) d.put("http_status", httpStatus);
        if (code != null) d.put("code", code);
        inTenant(tenantId, () -> ledger(tenantId, card.subscriptionId(), "test_tool_delete_card_token", d));
        log.info("billing test tool delete-card-token tenant={} payment_method={} outcome={}", tenantId, card.id(),
                outcome);
        out.put("outcome", outcome);
        if ("DELETED".equals(outcome)) return new Result(HttpStatus.OK, out);
        out.put("code", "KASHIER_DELETE_FAILED");
        return new Result(HttpStatus.BAD_GATEWAY, out);
    }

    // ── X2 end-period-now ───────────────────────────────────────────────────────

    /**
     * X2 — re-anchors an ACTIVE test subscription so its current period ends {@code inDays} days from now (0 = one
     * minute ago): a scheduled change / cancel then ends at the next hourly run, a renewal is due. Refused while an
     * attempt is in flight or a period is still open.
     */
    public Result endPeriodNow(UUID tenantId, Integer inDays, boolean apply) {
        Result g = gate(tenantId);
        if (g != null) return g;
        int days = inDays == null ? 0 : inDays;
        if (days < 0 || days > MAX_DAYS) return Result.refused(HttpStatus.BAD_REQUEST, "BAD_DAYS");
        return inTenant(tenantId, () -> {
            lock(tenantId);
            List<Map<String, Object>> subs = jdbc.queryForList("""
                    SELECT id, state, mode, interval, current_period_start, current_period_end, anchor_at
                      FROM billing_subscriptions WHERE tenant_id = ? FOR UPDATE
                    """, tenantId);
            if (subs.isEmpty() || !"active".equals(subs.get(0).get("state"))) {
                return Result.refused(HttpStatus.CONFLICT, "NOT_ACTIVE");
            }
            Map<String, Object> s = subs.get(0);
            if (!"test".equals(s.get("mode"))) return Result.refused(HttpStatus.CONFLICT, "LIVE_SUBSCRIPTION_REFUSED");
            if (inFlight(tenantId)) return Result.refused(HttpStatus.CONFLICT, "ATTEMPT_IN_FLIGHT");
            UUID subId = (UUID) s.get("id");
            Integer open = jdbc.queryForObject("SELECT count(*) FROM billing_periods WHERE tenant_id = ? "
                    + "AND subscription_id = ? AND status = 'open'", Integer.class, tenantId, subId);
            if (open != null && open > 0) return Result.refused(HttpStatus.CONFLICT, "OPEN_PERIOD");

            OffsetDateTime oldEnd = odt(s.get("current_period_end"));
            Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
            OffsetDateTime newEnd = OffsetDateTime.ofInstant(
                    days == 0 ? now.minus(Duration.ofMinutes(1)) : now.plus(Duration.ofDays(days)), ZoneOffset.UTC);
            OffsetDateTime newStart = previousBoundary(newEnd, (String) s.get("interval"));
            Map<String, Object> out = base(tenantId, apply);
            out.put("subscriptionId", subId.toString());
            out.put("from", Map.of("currentPeriodEnd", String.valueOf(oldEnd),
                    "anchorAt", String.valueOf(odt(s.get("anchor_at")))));
            out.put(apply ? "set" : "wouldSet", Map.of("currentPeriodStart", newStart.toString(),
                    "currentPeriodEnd", newEnd.toString(), "anchorAt", newEnd.toString()));
            if (!apply) return new Result(HttpStatus.OK, out);
            if (!new BillingSubscriptionWriter(jdbc).testReanchor(tenantId, subId, oldEnd, newStart, newEnd)) {
                return Result.refused(HttpStatus.CONFLICT, "CHANGED");
            }
            ObjectNode d = JSON.createObjectNode();
            d.put("from_period_end", String.valueOf(oldEnd.toInstant()));
            d.put("to_period_end", newEnd.toInstant().toString());
            d.put("to_period_start", newStart.toInstant().toString());
            d.put("in_days", days);
            ledger(tenantId, subId, "test_tool_end_period_now", d);
            log.info("billing test tool end-period-now tenant={} subscription={} period_end {} -> {}", tenantId, subId,
                    oldEnd, newEnd);
            return new Result(HttpStatus.OK, out);
        });
    }

    /** The boundary one interval before {@code end}, on the Cairo calendar (BillingPeriods' rules). */
    static OffsetDateTime previousBoundary(OffsetDateTime end, String interval) {
        var local = end.atZoneSameInstant(BillingPeriods.CAIRO);
        var back = "year".equals(interval) ? local.minusYears(1) : local.minusMonths(1);
        return back.toOffsetDateTime().withOffsetSameInstant(ZoneOffset.UTC);
    }

    // ── X3 backdate ─────────────────────────────────────────────────────────────

    public static final Set<String> BACKDATE = Set.of("past_due_since", "trial_ends_at", "card_expiry");

    /**
     * X3 — moves one date so a time-based path is due now:
     * {@code past_due_since} (so the 03:00 downgrade time has passed), {@code trial_ends_at} ({@code days} 0 = a minute
     * ago, N = N days from now), {@code card_expiry} (the active
     * test card expires the month before the next renewal, or {@code month} / {@code year} when given).
     */
    public Result backdate(UUID tenantId, String what, Integer days, Integer month, Integer year, boolean apply) {
        Result g = gate(tenantId);
        if (g != null) return g;
        if (what == null || !BACKDATE.contains(what)) return Result.refused(HttpStatus.BAD_REQUEST, "BAD_WHAT");
        return switch (what) {
            case "past_due_since" -> pastDueSince(tenantId, apply);
            case "trial_ends_at" -> trialEnd(tenantId, days, apply);
            default -> cardExpiry(tenantId, month, year, apply);
        };
    }

    private Result pastDueSince(UUID tenantId, boolean apply) {
        return inTenant(tenantId, () -> {
            lock(tenantId);
            List<Map<String, Object>> subs = jdbc.queryForList("SELECT id, state, mode, past_due_since "
                    + "FROM billing_subscriptions WHERE tenant_id = ? FOR UPDATE", tenantId);
            if (subs.isEmpty() || !"past_due".equals(subs.get(0).get("state"))) {
                return Result.refused(HttpStatus.CONFLICT, "NOT_PAST_DUE");
            }
            Map<String, Object> s = subs.get(0);
            if (!"test".equals(s.get("mode"))) return Result.refused(HttpStatus.CONFLICT, "LIVE_SUBSCRIPTION_REFUSED");
            UUID subId = (UUID) s.get("id");
            OffsetDateTime old = odt(s.get("past_due_since"));
            // grace + 25 h back: the first 03:00 Cairo after since + grace is then at least an hour ago.
            Instant newSince = Instant.now().truncatedTo(ChronoUnit.SECONDS)
                    .minus(recovery.downgradeMinGrace()).minus(Duration.ofHours(25));
            Map<String, Object> out = base(tenantId, apply);
            out.put("what", "past_due_since");
            out.put("from", String.valueOf(old));
            out.put(apply ? "set" : "wouldSet", newSince.toString());
            out.put("downgradeAt", BillingDowngrade.downgradeAt(newSince, recovery.downgradeMinGrace()).toString());
            if (!apply) return new Result(HttpStatus.OK, out);
            if (!new BillingSubscriptionWriter(jdbc).testSetPastDueSince(tenantId, subId, old,
                    OffsetDateTime.ofInstant(newSince, ZoneOffset.UTC))) {
                return Result.refused(HttpStatus.CONFLICT, "CHANGED");
            }
            ObjectNode d = JSON.createObjectNode();
            d.put("what", "past_due_since");
            d.put("from", String.valueOf(old.toInstant()));
            d.put("to", newSince.toString());
            ledger(tenantId, subId, "test_tool_backdate", d);
            return new Result(HttpStatus.OK, out);
        });
    }

    private Result trialEnd(UUID tenantId, Integer daysIn, boolean apply) {
        int days = daysIn == null ? 0 : daysIn;
        if (days < 0 || days > MAX_DAYS) return Result.refused(HttpStatus.BAD_REQUEST, "BAD_DAYS");
        return inTenant(tenantId, () -> {
            lock(tenantId);
            List<Map<String, Object>> subs = jdbc.queryForList("SELECT id, state, trial_ends_at "
                    + "FROM billing_subscriptions WHERE tenant_id = ? FOR UPDATE", tenantId);
            if (subs.isEmpty() || !"trialing".equals(subs.get(0).get("state"))
                    || subs.get(0).get("trial_ends_at") == null) {
                return Result.refused(HttpStatus.CONFLICT, "NOT_TRIALING");
            }
            UUID subId = (UUID) subs.get(0).get("id");
            Instant old = odt(subs.get(0).get("trial_ends_at")).toInstant();
            Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
            Instant newEnd = days == 0 ? now.minus(Duration.ofMinutes(1)) : now.plus(Duration.ofDays(days));
            Map<String, Object> out = base(tenantId, apply);
            out.put("what", "trial_ends_at");
            out.put("from", old.toString());
            out.put(apply ? "set" : "wouldSet", newEnd.toString());
            if (!apply) return new Result(HttpStatus.OK, out);
            if (!new BillingSubscriptionWriter(jdbc).testSetTrialEnd(tenantId, subId, old, newEnd)) {
                return Result.refused(HttpStatus.CONFLICT, "CHANGED");
            }
            ObjectNode d = JSON.createObjectNode();
            d.put("what", "trial_ends_at");
            d.put("from", old.toString());
            d.put("to", newEnd.toString());
            ledger(tenantId, subId, "test_tool_backdate", d);
            return new Result(HttpStatus.OK, out);
        });
    }

    private Result cardExpiry(UUID tenantId, Integer month, Integer year, boolean apply) {
        if ((month == null) != (year == null)) return Result.refused(HttpStatus.BAD_REQUEST, "MONTH_AND_YEAR");
        if (month != null && (month < 1 || month > 12 || year < 2000 || year > 2100)) {
            return Result.refused(HttpStatus.BAD_REQUEST, "BAD_MONTH");
        }
        return inTenant(tenantId, () -> {
            List<Map<String, Object>> pms = jdbc.queryForList("SELECT id, exp_month, exp_year FROM billing_payment_methods "
                    + "WHERE tenant_id = ? AND mode = 'test' AND status = 'active' FOR UPDATE", tenantId);
            if (pms.size() != 1) return Result.refused(HttpStatus.CONFLICT, "NO_ACTIVE_TEST_CARD");
            UUID pm = (UUID) pms.get(0).get("id");
            YearMonth target;
            if (month != null) {
                target = YearMonth.of(year, month);
            } else {
                List<Object> end = jdbc.queryForList("SELECT current_period_end FROM billing_subscriptions "
                        + "WHERE tenant_id = ? AND state = 'active' AND mode = 'test'", Object.class, tenantId);
                if (end.isEmpty() || end.get(0) == null) return Result.refused(HttpStatus.CONFLICT, "NOT_ACTIVE");
                target = YearMonth.from(odt(end.get(0)).atZoneSameInstant(BillingPeriods.CAIRO)).minusMonths(1);
            }
            Object fromMonth = pms.get(0).get("exp_month");
            Object fromYear = pms.get(0).get("exp_year");
            Map<String, Object> out = base(tenantId, apply);
            out.put("what", "card_expiry");
            out.put("paymentMethodId", pm.toString());
            out.put("from", fromMonth + "/" + fromYear);
            out.put(apply ? "set" : "wouldSet", target.getMonthValue() + "/" + target.getYear());
            if (!apply) return new Result(HttpStatus.OK, out);
            jdbc.update("UPDATE billing_payment_methods SET exp_month = ?, exp_year = ? "
                    + "WHERE id = ? AND tenant_id = ? AND mode = 'test' AND status = 'active'",
                    target.getMonthValue(), target.getYear(), pm, tenantId);
            ObjectNode d = JSON.createObjectNode();
            d.put("what", "card_expiry");
            d.put("payment_method_id", pm.toString());
            d.put("from", fromMonth + "/" + fromYear);
            d.put("to", target.getMonthValue() + "/" + target.getYear());
            ledger(tenantId, subscriptionId(tenantId), "test_tool_backdate", d);
            return new Result(HttpStatus.OK, out);
        });
    }

    // ── X4 run-daily ────────────────────────────────────────────────────────────

    public static final Set<String> JOBS = Set.of("trial-reminders", "card-expiry", "plan-usage-notices");

    /**
     * X4 — runs one DAILY job's step for this tenant now (the job's own switches, rules and notice keys). Hourly jobs
     * are not covered — they run within the hour.
     */
    public Result runDaily(UUID tenantId, String job, boolean apply) {
        Result g = gate(tenantId);
        if (g != null) return g;
        if (job == null || !JOBS.contains(job)) return Result.refused(HttpStatus.BAD_REQUEST, "BAD_JOB");
        Map<String, Object> out = base(tenantId, apply);
        out.put("job", job);
        if (!apply) {
            out.put("wouldRun", job);
            return new Result(HttpStatus.OK, out);
        }
        Instant now = Instant.now();
        Integer queued = inTenant(tenantId, () -> {
            int n = switch (job) {
                case "trial-reminders" -> trialReminders.remindTenant(tenantId) ? 1 : 0;
                case "card-expiry" -> cardExpiry.scanTenant(tenantId, now) ? 1 : 0;
                default -> planLimitNotices.sweepTenant(tenantId);
            };
            ObjectNode d = JSON.createObjectNode();
            d.put("job", job);
            d.put("queued", n);
            ledger(tenantId, subscriptionId(tenantId), "test_tool_run_daily", d);
            return n;
        });
        out.put("queued", queued);
        log.info("billing test tool run-daily tenant={} job={} queued={}", tenantId, job, queued);
        return new Result(HttpStatus.OK, out);
    }

    // ── helpers ─────────────────────────────────────────────────────────────────

    private <T> T inTenant(UUID tenantId, Supplier<T> work) {
        return TenantContext.runAs(tenantId, () -> tx.execute(s -> work.get()));
    }

    private void lock(UUID tenantId) {
        jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", tenantId + ":billing-checkout");
    }

    private boolean inFlight(UUID tenantId) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM billing_charge_attempts WHERE tenant_id = ? "
                + "AND status IN ('pending', 'failed_ambiguous', 'needs_review')", Integer.class, tenantId);
        return n != null && n > 0;
    }

    private UUID subscriptionId(UUID tenantId) {
        List<UUID> ids = jdbc.queryForList("SELECT id FROM billing_subscriptions WHERE tenant_id = ?", UUID.class,
                tenantId);
        return ids.isEmpty() ? null : ids.get(0);
    }

    /** The ONE ledger row of an applied tool (actor ops; the caller's transaction). */
    private Object ledger(UUID tenantId, UUID subscriptionId, String type, ObjectNode details) {
        jdbc.update("INSERT INTO billing_events (tenant_id, subscription_id, type, actor_type, details) "
                + "VALUES (?, ?, ?, 'ops', ?::jsonb)", tenantId, subscriptionId, type, details.toString());
        return null;
    }

    private static Map<String, Object> base(UUID tenantId, boolean apply) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("tenantId", tenantId.toString());
        m.put("apply", apply);
        return m;
    }

    private static OffsetDateTime odt(Object v) {
        if (v == null) return null;
        if (v instanceof OffsetDateTime o) return o;
        if (v instanceof java.sql.Timestamp t) return OffsetDateTime.ofInstant(t.toInstant(), ZoneOffset.UTC);
        throw new IllegalArgumentException("not a timestamp");
    }
}
