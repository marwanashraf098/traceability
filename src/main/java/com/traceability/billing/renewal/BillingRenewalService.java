package com.traceability.billing.renewal;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.traceability.billing.BillingCardCipher;
import com.traceability.billing.BillingPeriods;
import com.traceability.billing.BillingRollout;
import com.traceability.billing.BillingActor;
import com.traceability.billing.BillingSubscriptionWriter;
import com.traceability.billing.kashier.KashierAmount;
import com.traceability.billing.kashier.KashierClient;
import com.traceability.billing.kashier.KashierProvider;
import com.traceability.billing.kashier.MerchantOrderIds;
import com.traceability.billing.checkout.BillingException;
import com.traceability.billing.receipt.BillingReceipts;
import com.traceability.billing.recovery.BillingDowngrade;
import com.traceability.billing.recovery.BillingNotices;
import com.traceability.billing.recovery.BillingRecoverySettings;
import com.traceability.tenancy.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Kashier S5 — THE renewal engine: charges a subscription's saved card for its next period, exactly once.
 *
 * <p><b>Claim before call</b> ({@link #renew}):
 * <ol>
 *   <li>Transaction 1 (runAs tenant, the tenant's billing advisory lock — the same key as S4's checkout): re-check every
 *       skip rule; create the next period (start = the current period's end, end = the next Cairo anchor boundary,
 *       plan + plan_version + amount FROM THE SUBSCRIPTION — never the catalog's latest version) and a 'renewal'
 *       attempt 'pending' with {@code send_started_at} NULL, a NEW {@link MerchantOrderIds} reference and the active
 *       card of the subscription's mode. The unique (tenant, period_start) and the one-in-flight-per-period unique
 *       ('pending' / 'failed_ambiguous' / 'needs_review') make a second claim impossible. Commit.</li>
 *   <li>Transaction 2: stamp {@code send_started_at}, a conditional UPDATE ({@code status = 'pending' AND
 *       send_started_at IS NULL}) — the ONE-sender guard. 0 rows → nothing is sent. Commit. (A crash before this leaves
 *       'pending' with no send_started_at: provably never sent.)</li>
 *   <li>No transaction: the card is decrypted in memory only and {@code payWithToken} is called ONCE.</li>
 *   <li>The result is recorded through the same guarded writes the reconciler and the webhook settle use
 *       ({@link #settleByLookup}). A CAPTURED answer is confirmed by the exact-reference order lookup before anything
 *       is marked paid (transaction id + amount + currency + reference must match).</li>
 * </ol>
 * Never re-sent: an AMBIGUOUS result → failed_ambiguous; only the reference lookup settles it. Outcomes are classified
 * by {@link RenewalClassification} (the one table).
 *
 * <p>The card token and agreement id live only in {@link #send}'s memory: never logged, never in the ledger, never a
 * job argument. Ledger rows carry ids, amounts, codes and reasons only.
 */
@Component
public class BillingRenewalService {

    private static final Logger log = LoggerFactory.getLogger(BillingRenewalService.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> OPEN = Set.of("pending", "failed_ambiguous");

    public enum Outcome {
        NOTHING, NOT_DUE, SKIPPED, DRY_RUN, IN_FLIGHT, SUCCEEDED, DECLINED, FAILED, AMBIGUOUS, NEEDS_REVIEW, WAITING,
        /** A5b — the period that starts now is complimentary: the subscription moved onto it, nothing charged. */
        COMPLIMENTARY
    }

    record Sub(UUID id, UUID tenantId, String state, String mode, String planCode, String interval, int planVersion,
               OffsetDateTime periodStart, OffsetDateTime periodEnd, OffsetDateTime anchorAt, boolean cancelAtPeriodEnd,
               String scheduledPlanCode, String scheduledInterval, Integer scheduledPlanVersion) {}

    record Claim(UUID attemptId, UUID periodId, String ref, long amountMinor, OffsetDateTime periodStart,
                 OffsetDateTime periodEnd) {}

    /** Result of transaction 1: a claim, or why there is none. */
    record Decision(Outcome outcome, String reason, Claim claim) {}

    record Attempt(UUID id, UUID tenantId, UUID periodId, String status, String mode, long amountMinor, String currency,
                   String ref, String transactionId, String kashierOrderId, OffsetDateTime sendStartedAt,
                   OffsetDateTime createdAt, UUID paymentMethodId) {}

    private final BillingRenewalKashier kashier;
    private final KashierProvider provider;
    private final BillingCardCipher cipher;
    private final BillingRollout rollout;
    private final BillingRenewalSettings settings;
    private final BillingRenewalAlerter alerter;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final BillingReceipts receipts;
    private final BillingNotices notices;
    private final BillingRecoverySettings recovery;

    /** Kashier S7b — the keep step / restore (optional: a hand-built instance has none). */
    private com.traceability.billing.keep.PlanKeepHook keepHook;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPlanKeepHook(com.traceability.billing.keep.PlanKeepHook keepHook) {
        this.keepHook = keepHook;
    }


    public BillingRenewalService(BillingRenewalKashier kashier, KashierProvider provider, BillingCardCipher cipher,
                                 BillingRollout rollout, BillingRenewalSettings settings, BillingRenewalAlerter alerter,
                                 JdbcTemplate jdbc, PlatformTransactionManager txm, BillingReceipts receipts,
                                 BillingNotices notices, BillingRecoverySettings recovery) {
        this.kashier = kashier;
        this.provider = provider;
        this.cipher = cipher;
        this.rollout = rollout;
        this.settings = settings;
        this.alerter = alerter;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txm);
        this.receipts = receipts;
        this.notices = notices;
        this.recovery = recovery;
    }

    public String runningMode() {
        return provider.config().mode().name().toLowerCase(Locale.ROOT);
    }

    // ── renew ───────────────────────────────────────────────────────────────────

    /**
     * Renews one subscription. {@code cutoff}: the period must end before it (the daily job passes the start of
     * tomorrow in Cairo); null = no due check (ops renew-now, test mode only — the caller checks that).
     * {@code dryRun}: run every check and log what would be charged; write nothing, call nothing.
     */
    public Outcome renew(UUID tenantId, UUID subscriptionId, OffsetDateTime cutoff, String source, boolean dryRun) {
        if (!provider.available()) return Outcome.NOTHING;
        String mode = runningMode();
        Decision d = TenantContext.runAs(tenantId, () -> tx.execute(s -> claim(tenantId, subscriptionId, cutoff, mode,
                source, dryRun)));
        if (d == null) return Outcome.NOTHING;
        if (d.outcome() == Outcome.SKIPPED) {
            log.info("billing renewal skipped tenant={} subscription={} reason={} source={}", tenantId, subscriptionId,
                    d.reason(), source);
            return d.outcome();
        }
        if (d.outcome() == Outcome.DRY_RUN) {
            Claim c = d.claim();
            log.info("billing renewal DRY RUN tenant={} subscription={} would charge amount_minor={} for period {} → {} "
                    + "mode={} source={}", tenantId, subscriptionId, c.amountMinor(), c.periodStart(), c.periodEnd(),
                    mode, source);
            return d.outcome();
        }
        if (d.claim() == null) return d.outcome();
        return send(tenantId, d.claim().attemptId(), source);
    }

    private Decision claim(UUID tenantId, UUID subscriptionId, OffsetDateTime cutoff, String mode, String source,
                           boolean dryRun) {
        jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", tenantId + ":billing-checkout");
        Sub sub = loadSub(tenantId, subscriptionId);
        if (sub == null) return new Decision(Outcome.NOTHING, null, null);
        if (!"active".equals(sub.state())) return skip(sub, "not_active", source, dryRun);
        if (!mode.equals(sub.mode())) return skip(sub, "mode_mismatch", source, dryRun);
        if (sub.periodEnd() == null) return skip(sub, "no_period", source, dryRun);
        if (cutoff != null && !sub.periodEnd().isBefore(cutoff)) return new Decision(Outcome.NOT_DUE, null, null);
        if (!rollout.on(tenantId)) return skip(sub, "billing_off", source, dryRun);
        if (sub.cancelAtPeriodEnd()) return skip(sub, "cancel_at_period_end", source, dryRun);
        // S7a: a scheduled downgrade / interval change renews at the FROZEN scheduled version, and only once the period
        // has really ended (never mid-period: the daily 10:00 run waits, the hourly :20 job charges it after the end).
        boolean scheduled = sub.scheduledPlanCode() != null;
        if (scheduled && sub.periodEnd().isAfter(OffsetDateTime.now(ZoneOffset.UTC))) {
            return new Decision(Outcome.NOT_DUE, null, null);
        }
        String planCode = scheduled ? sub.scheduledPlanCode() : sub.planCode();
        String interval = scheduled ? sub.scheduledInterval() : sub.interval();
        int planVersion = scheduled ? sub.scheduledPlanVersion() : sub.planVersion();
        // S7a: an upgrade charge in flight (it may change this subscription's plan) holds the renewal.
        Integer prorations = jdbc.queryForObject("""
                SELECT count(*) FROM billing_charge_attempts
                 WHERE tenant_id = ? AND kind = 'proration' AND status IN ('pending', 'failed_ambiguous', 'needs_review')
                """, Integer.class, tenantId);
        if (prorations != null && prorations > 0) return new Decision(Outcome.IN_FLIGHT, null, null);

        // A5b: a complimentary period (an admin's "next month free") is treated as paid — before any card / customer /
        // price check, so a store without a saved card gets it too. Nothing is charged, no attempt, no receipt.
        List<Map<String, Object>> comp = jdbc.queryForList("SELECT id, subscription_id, period_end FROM billing_periods "
                + "WHERE tenant_id = ? AND period_start = ? AND status = 'complimentary'", tenantId, sub.periodEnd());
        if (!comp.isEmpty()) return complimentary(sub, comp.get(0), source, dryRun);

        List<UUID> pm = jdbc.queryForList("SELECT id FROM billing_payment_methods WHERE tenant_id = ? AND mode = ? "
                + "AND status = 'active'", UUID.class, tenantId, sub.mode());
        if (pm.isEmpty()) return skip(sub, "no_payment_method", source, dryRun);
        List<String> customer = jdbc.queryForList("SELECT customer_reference FROM billing_customers WHERE tenant_id = ? "
                + "AND mode = ?", String.class, tenantId, sub.mode());
        if (customer.isEmpty()) return skip(sub, "no_customer_reference", source, dryRun);
        // The price of the subscription's OWN plan version (or the scheduled change's frozen version) — never the
        // catalog's latest (a price change needs 30 days' notice and moves plan_version explicitly).
        List<Long> price = jdbc.queryForList("SELECT amount_minor FROM billing_plans WHERE code = ? AND interval = ? "
                + "AND version = ?", Long.class, planCode, interval, planVersion);
        if (price.isEmpty()) return skip(sub, "plan_version_missing", source, dryRun);
        long amount = price.get(0);
        if (amount < KashierAmount.MIN_MINOR || amount > provider.config().maxAmountMinor()) {
            return skip(sub, "amount_not_chargeable", source, dryRun);
        }

        OffsetDateTime start = sub.periodEnd();
        OffsetDateTime anchor = sub.anchorAt() != null ? sub.anchorAt() : sub.periodStart();
        if (anchor == null) return skip(sub, "no_anchor", source, dryRun);
        // S7a: an interval change starts a new cycle — its anchor is the boundary itself.
        if (!interval.equals(sub.interval())) anchor = start;
        OffsetDateTime end = BillingPeriods.nextBoundary(anchor, interval, start);

        List<Map<String, Object>> periods = jdbc.queryForList("SELECT id, subscription_id, status, period_end, "
                + "amount_minor, plan_code, interval, plan_version FROM billing_periods WHERE tenant_id = ? "
                + "AND period_start = ?", tenantId, start);
        UUID periodId = null;
        if (!periods.isEmpty()) {
            Map<String, Object> p = periods.get(0);
            if (!sub.id().equals(p.get("subscription_id")) || !"open".equals(p.get("status"))) {
                return skip(sub, "period_conflict", source, dryRun);
            }
            periodId = (UUID) p.get("id");
            Map<String, Object> counts = jdbc.queryForMap("""
                    SELECT count(*) FILTER (WHERE status IN ('pending', 'failed_ambiguous', 'needs_review')) AS in_flight,
                           count(*) FILTER (WHERE status = 'succeeded') AS succeeded,
                           count(*) FILTER (WHERE status = 'declined') AS declined
                      FROM billing_charge_attempts WHERE period_id = ?
                    """, periodId);
            if (((Number) counts.get("in_flight")).longValue() > 0) return new Decision(Outcome.IN_FLIGHT, null, null);
            if (((Number) counts.get("succeeded")).longValue() > 0) return skip(sub, "period_already_paid", source, dryRun);
            // A declined period is S6's ("Pay now"); the daily job never charges it again.
            if (((Number) counts.get("declined")).longValue() > 0) return skip(sub, "period_declined", source, dryRun);
            amount = ((Number) p.get("amount_minor")).longValue();
            planCode = (String) p.get("plan_code");
            interval = (String) p.get("interval");
            planVersion = ((Number) p.get("plan_version")).intValue();
            end = jdbc.queryForObject("SELECT period_end FROM billing_periods WHERE id = ?",
                    OffsetDateTime.class, periodId);
        }

        UUID attemptId = UUID.randomUUID();
        String ref = MerchantOrderIds.generate(tenantId, attemptId);
        if (dryRun) return new Decision(Outcome.DRY_RUN, null, new Claim(attemptId, periodId, ref, amount, start, end));

        if (periodId == null) {
            periodId = jdbc.queryForObject("""
                    INSERT INTO billing_periods
                        (tenant_id, subscription_id, period_start, period_end, plan_code, interval, plan_version,
                         amount_minor, status)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'open') RETURNING id
                    """, UUID.class, tenantId, sub.id(), start, end, planCode, interval, planVersion, amount);
        }
        try {
            jdbc.update("""
                    INSERT INTO billing_charge_attempts
                        (id, tenant_id, period_id, kind, merchant_order_id, amount_minor, mode, status, plan_code,
                         interval, plan_version, payment_method_id)
                    VALUES (?, ?, ?, 'renewal', ?, ?, ?, 'pending', ?, ?, ?, ?)
                    """, attemptId, tenantId, periodId, ref, amount, sub.mode(), planCode, interval, planVersion,
                    pm.get(0));
        } catch (DuplicateKeyException e) {
            return new Decision(Outcome.IN_FLIGHT, null, null);   // the unique index: someone else holds this period
        }
        ObjectNode det = details(attemptId, ref, amount, sub.mode(), source);
        det.put("period_id", periodId.toString());
        det.put("period_start", start.toString());
        det.put("period_end", end.toString());
        det.put("plan_code", planCode);
        det.put("interval", interval);
        det.put("plan_version", planVersion);
        if (scheduled) det.put("scheduled_change", true);
        det.put("payment_method_id", pm.get(0).toString());
        ledger(tenantId, sub.id(), "renewal_claimed", source, det);
        return new Decision(Outcome.NOTHING, null, new Claim(attemptId, periodId, ref, amount, start, end));
    }

    /** Skips are logged by the caller; the ledger gets ONE row per subscription + period + reason (no daily spam). */
    private Decision skip(Sub sub, String reason, String source, boolean dryRun) {
        if (!dryRun) {
            String periodEnd = sub.periodEnd() == null ? "" : sub.periodEnd().toString();
            Integer seen = jdbc.queryForObject("""
                    SELECT count(*) FROM billing_events
                     WHERE tenant_id = ? AND subscription_id = ? AND type = 'renewal_skipped'
                       AND details->>'reason' = ? AND details->>'period_end' = ?
                    """, Integer.class, sub.tenantId(), sub.id(), reason, periodEnd);
            if (seen == null || seen == 0) {
                ObjectNode d = JSON.createObjectNode();
                d.put("reason", reason);
                d.put("period_end", periodEnd);
                d.put("source", source);
                ledger(sub.tenantId(), sub.id(), "renewal_skipped", source, d);
            }
        }
        return new Decision(Outcome.SKIPPED, reason, null);
    }

    // ── send (the one Kashier charge) ───────────────────────────────────────────

    private Outcome send(UUID tenantId, UUID attemptId, String source) {
        record Prepared(Attempt a, String tokenEnc, String agreementEnc, String customerRef) {}
        Prepared p = TenantContext.runAs(tenantId, () -> tx.execute(s -> {
            int n = jdbc.update("UPDATE billing_charge_attempts SET send_started_at = clock_timestamp() "
                    + "WHERE id = ? AND kind = 'renewal' AND status = 'pending' AND send_started_at IS NULL", attemptId);
            if (n != 1) return null;   // not ours to send (already sent, or settled)
            Attempt a = loadAttempt(attemptId);
            Map<String, Object> card = jdbc.queryForMap("SELECT card_token_encrypted, agreement_id_encrypted "
                    + "FROM billing_payment_methods WHERE id = ? AND tenant_id = ?", a.paymentMethodId(), tenantId);
            String customer = jdbc.queryForObject("SELECT customer_reference FROM billing_customers WHERE tenant_id = ? "
                    + "AND mode = ?", String.class, tenantId, a.mode());
            return new Prepared(a, (String) card.get("card_token_encrypted"), (String) card.get("agreement_id_encrypted"),
                    customer);
        }));
        if (p == null) return Outcome.NOTHING;
        Attempt a = p.a();

        KashierClient.PaymentResult result;
        try {
            KashierAmount amount = KashierAmount.ofMinor(a.amountMinor(), provider.config().maxAmountMinor());
            KashierClient.CardCredentials card = new KashierClient.CardCredentials(
                    cipher.decryptCardToken(tenantId, a.paymentMethodId(), a.mode(), p.tokenEnc()),
                    cipher.decryptAgreementId(tenantId, a.paymentMethodId(), a.mode(), p.agreementEnc()));
            result = kashier.pay(a.ref(), amount, card, p.customerRef());   // ONE attempt, no transaction open
        } catch (RuntimeException e) {
            // It may or may not have left: never re-sent, the reconciler looks the reference up.
            log.warn("billing renewal send failed unexpectedly tenant={} attempt={} error={}", tenantId, attemptId,
                    e.getClass().getSimpleName());
            result = null;
        }
        return record(a, result, source);
    }

    private Outcome record(Attempt a, KashierClient.PaymentResult r, String source) {
        RenewalClassification.Kind kind = RenewalClassification.of(r);
        String code = r == null ? null : r.code();
        log.info("billing renewal sent tenant={} attempt={} result={} code={} source={}", a.tenantId(), a.id(), kind,
                code, source);
        return switch (kind) {
            case CAPTURED -> {
                String txId = r.transactionId();
                // Remember what the response said before anything else (a crash after this still has it to match).
                TenantContext.runAs(a.tenantId(), () -> tx.execute(s -> jdbc.update("""
                        UPDATE billing_charge_attempts
                           SET transaction_id = COALESCE(transaction_id, ?), kashier_order_id = COALESCE(kashier_order_id, ?),
                               response_code = ?
                         WHERE id = ? AND status = 'pending'
                        """, txId, r.kashierOrderId(), code, a.id())));
                Outcome o = settleByLookup(a.tenantId(), a.id(), txId, source);
                if (o == Outcome.NOTHING) warnIfSettledDifferently(a, txId);
                yield o;
            }
            case AMBIGUOUS -> ambiguous(a, code, source);
            case NOT_SENT -> failed(a, "not_sent", code, source, Set.of("pending"));
            case REJECTED -> failed(a, "rejected", code, source, Set.of("pending"));
            case CARD_DECLINED -> declined(a, code, source, OPEN);
        };
    }

    /** The response came after the webhook / reconciler had already settled the attempt: they must agree. */
    private void warnIfSettledDifferently(Attempt a, String responseTxId) {
        Attempt now = TenantContext.runAs(a.tenantId(), () -> tx.execute(s -> loadAttempt(a.id())));
        if (now == null) return;
        if (!"succeeded".equals(now.status())
                || (responseTxId != null && now.transactionId() != null && !responseTxId.equals(now.transactionId()))) {
            log.warn("billing renewal response disagrees with the settled attempt tenant={} attempt={} status={} — "
                    + "left for ops", a.tenantId(), a.id(), now.status());
            alerter.alert("Renewal response disagrees with the settled attempt",
                    "tenant " + a.tenantId() + ", attempt " + a.id() + ": Kashier answered CAPTURED but the attempt is "
                            + now.status() + " (or another transaction id). Check it in the Kashier dashboard.");
        }
    }

    // ── settle by the exact-reference lookup (response, reconciler, webhook) ───────

    /**
     * Settles one OPEN renewal attempt ('pending' / 'failed_ambiguous') from Kashier's order for its exact reference.
     * The one path to 'succeeded'. Idempotent: a settled attempt is NOTHING. {@code knownTxId}: the transaction id the
     * payWithToken response carried (null from the webhook / reconciler).
     */
    public Outcome settleByLookup(UUID tenantId, UUID attemptId, String knownTxId, String source) {
        if (!provider.available()) return Outcome.NOTHING;
        Attempt a = TenantContext.runAs(tenantId, () -> tx.execute(s -> loadAttempt(attemptId)));
        if (a == null || !OPEN.contains(a.status())) return Outcome.NOTHING;
        if ("pending".equals(a.status()) && a.sendStartedAt() == null) return Outcome.NOTHING;   // not sent yet
        if (!runningMode().equals(a.mode())) return Outcome.NOTHING;

        KashierClient.OrderLookup lookup;
        try {
            lookup = kashier.orderByReference(a.ref());   // no transaction open here
        } catch (RuntimeException e) {
            touch(a);
            return Outcome.WAITING;
        }
        if (lookup == null || lookup.outcome() == KashierClient.LookupOutcome.AMBIGUOUS) {
            touch(a);
            return Outcome.WAITING;
        }
        if (lookup.outcome() == KashierClient.LookupOutcome.NOT_FOUND || lookup.order() == null) {
            OffsetDateTime sent = a.sendStartedAt();
            if (sent.plus(settings.notFoundWindow()).isBefore(OffsetDateTime.now(ZoneOffset.UTC))) {
                return needsReview(a, List.of("not_found_at_kashier"), source, OPEN);
            }
            touch(a);
            return Outcome.WAITING;
        }
        return apply(a, judge(a, lookup.order(), knownTxId), source, OPEN);
    }

    /** What Kashier's order says about one attempt. Pure: no DB, no Kashier call. */
    public enum VerdictKind {
        /** Captured, and reference / transaction / amount / currency all match → succeeded. */
        CAPTURED,
        /** Captured, but something differs ({@code fields}) → needs_review. */
        CAPTURED_MISMATCH,
        /** Order FAILED with a card problem → declined (past_due). */
        CARD_DECLINED,
        /** Order FAILED for any other reason → failed 'rejected'. */
        REJECTED,
        /** Neither captured nor failed: still in progress at Kashier. */
        IN_PROGRESS
    }

    public record Verdict(VerdictKind kind, List<String> fields, String txId, String kashierOrderId, String code) {}

    /**
     * THE reading of a FOUND order (the response, the reconciler, the webhook settle and the ops resolve all use it).
     * {@code knownTxId}: the transaction id the payWithToken response carried, when there was one.
     */
    static Verdict judge(Attempt a, KashierClient.OrderInfo order, String knownTxId) {
        return judge(a.ref(), a.amountMinor(), a.currency(), a.transactionId(), order, knownTxId);
    }

    /**
     * THE reading of a found Kashier order for one charge attempt, by its fields (S7a: the proration engine uses it
     * too — one reading for every kind of charge).
     */
    public static Verdict judge(String attemptRef, long attemptAmountMinor, String attemptCurrency, String attemptTxId,
                                KashierClient.OrderInfo order, String knownTxId) {
        List<KashierClient.OrderTransaction> pays = new ArrayList<>();
        List<KashierClient.OrderTransaction> successes = new ArrayList<>();
        for (KashierClient.OrderTransaction t : order.transactions()) {
            if (!"pay".equalsIgnoreCase(Objects.toString(t.operation(), ""))) continue;
            pays.add(t);
            if ("SUCCESS".equalsIgnoreCase(Objects.toString(t.status(), ""))) successes.add(t);
        }
        String orderStatus = Objects.toString(order.status(), "").toUpperCase(Locale.ROOT);
        boolean captured = !successes.isEmpty() || "CAPTURED".equals(orderStatus)
                || (order.capturedMinor() != null && order.capturedMinor() > 0);
        if (captured) {
            List<String> fields = new ArrayList<>();
            if (!attemptRef.equals(order.merchantOrderId())) fields.add("merchant_order_id");
            if (successes.size() != 1) fields.add("transaction_count");
            KashierClient.OrderTransaction t = successes.size() == 1 ? successes.get(0) : null;
            String txId = t == null ? null : t.transactionId();
            if (t != null) {
                Long txAmount = t.amountMinor() != null ? t.amountMinor() : order.amountMinor();
                if (txAmount == null || txAmount != attemptAmountMinor) fields.add("amount");
                if (txId == null || (knownTxId != null && !knownTxId.equals(txId))
                        || (attemptTxId != null && !attemptTxId.equals(txId))) {
                    fields.add("transaction_id");
                }
            }
            if (order.capturedMinor() != null && order.capturedMinor() != attemptAmountMinor) fields.add("captured_amount");
            if (order.currency() == null || !order.currency().equalsIgnoreCase(attemptCurrency)) fields.add("currency");
            return fields.isEmpty()
                    ? new Verdict(VerdictKind.CAPTURED, List.of(), txId, order.kashierOrderId(), null)
                    : new Verdict(VerdictKind.CAPTURED_MISMATCH, List.copyOf(fields), txId, order.kashierOrderId(), null);
        }
        if ("FAILED".equals(orderStatus) && !pays.isEmpty()) {
            String code = pays.get(pays.size() - 1).code();
            return new Verdict(RenewalClassification.declined(code) == RenewalClassification.Kind.CARD_DECLINED
                    ? VerdictKind.CARD_DECLINED : VerdictKind.REJECTED, List.of(), null, order.kashierOrderId(), code);
        }
        return new Verdict(VerdictKind.IN_PROGRESS, List.of(), null, order.kashierOrderId(), null);
    }

    /** Applies a verdict through the guarded writes; {@code from}: the statuses the attempt may be settled from. */
    private Outcome apply(Attempt a, Verdict v, String source, Set<String> from) {
        return switch (v.kind()) {
            case CAPTURED -> succeeded(a, v.txId(), v.kashierOrderId(), source, from);
            case CAPTURED_MISMATCH -> needsReview(a, v.fields(), source, from);
            case CARD_DECLINED -> declined(a, v.code(), source, from);
            case REJECTED -> failed(a, "rejected", v.code(), source, from);
            case IN_PROGRESS -> {
                touch(a);
                yield Outcome.WAITING;   // an order still in progress at Kashier
            }
        };
    }

    // ── guarded writes ─────────────────────────────────────────────────────────

    private Outcome succeeded(Attempt a, String txId, String kashierOrderId, String source, Set<String> from) {
        record Done(boolean advanced, UUID subscriptionId) {}
        Done done = TenantContext.runAs(a.tenantId(), () -> tx.execute(s -> {
            Attempt locked = lock(a.id(), from);
            if (locked == null) return null;
            UUID subId = jdbc.queryForObject("SELECT subscription_id FROM billing_periods WHERE id = ? FOR UPDATE",
                    UUID.class, a.periodId());
            OffsetDateTime start = jdbc.queryForObject("SELECT period_start FROM billing_periods "
                    + "WHERE id = ?", OffsetDateTime.class, a.periodId());
            OffsetDateTime end = jdbc.queryForObject("SELECT period_end FROM billing_periods "
                    + "WHERE id = ?", OffsetDateTime.class, a.periodId());
            jdbc.queryForList("SELECT id FROM billing_subscriptions WHERE id = ? FOR UPDATE", subId);
            jdbc.update("""
                    UPDATE billing_charge_attempts
                       SET status = 'succeeded', transaction_id = COALESCE(?, transaction_id),
                           kashier_order_id = COALESCE(?, kashier_order_id), settled_at = now(), settled_by = ?
                     WHERE id = ? AND status = ?
                    """, txId, kashierOrderId, settledBy(source), a.id(), locked.status());
            jdbc.update("UPDATE billing_periods SET status = 'paid' WHERE id = ? AND status = 'open'", a.periodId());
            BillingSubscriptionWriter writer = new BillingSubscriptionWriter(jdbc);
            boolean moved = writer.advanceRenewal(a.tenantId(), subId, start, end);
            // S6a: a declined period paid after all (Pay now on the saved card) — past_due → active, same anchor.
            boolean recovered = !moved && writer.recoverFromPastDue(a.tenantId(), subId, start, end);
            boolean advanced = moved || recovered;
            // S7a: a period billed on a scheduled plan → the subscription takes that plan now (the boundary passed).
            UUID scheduledBy = keepHook == null ? null : keepHook.scheduledBy(subId);
            boolean switched = advanced && writer.switchToPeriodPlan(a.tenantId(), subId, start);
            // S7b: a scheduled change reached its boundary — the keep step for the new plan, same transaction.
            if (switched && keepHook != null) {
                keepHook.boundary(a.tenantId(), com.traceability.billing.keep.PlanKeep.TRIGGER_SCHEDULED_CHANGE,
                        start.toInstant(), scheduledBy);
            }
            // S5b: the receipt, under a savepoint — a receipt problem never stops this payment being recorded.
            receipts.issueWithinSettle(s, a.tenantId(), a.id());
            ObjectNode d = details(a.id(), a.ref(), a.amountMinor(), a.mode(), source);
            d.put("period_id", a.periodId().toString());
            d.put("period_start", start.toString());
            d.put("period_end", end.toString());
            if (a.paymentMethodId() != null) d.put("payment_method_id", a.paymentMethodId().toString());
            d.put("subscription_advanced", advanced);
            ledger(a.tenantId(), subId, "renewal_succeeded", source, d);
            if (switched) {
                ObjectNode c = details(a.id(), a.ref(), a.amountMinor(), a.mode(), source);
                c.put("period_id", a.periodId().toString());
                ledger(a.tenantId(), subId, "scheduled_change_applied", source, c);
            }
            if (recovered) {
                ObjectNode r = details(a.id(), a.ref(), a.amountMinor(), a.mode(), source);
                r.put("period_id", a.periodId().toString());
                r.put("via", "saved_card");
                ledger(a.tenantId(), subId, "subscription_recovered", source, r);
            }
            return new Done(advanced, subId);
        }));
        if (done == null) return Outcome.NOTHING;
        log.info("billing renewal succeeded tenant={} attempt={} advanced={} source={}", a.tenantId(), a.id(),
                done.advanced(), source);
        if (!done.advanced()) {
            alerter.alert("Renewal paid but the subscription did not move",
                    "tenant " + a.tenantId() + ", attempt " + a.id() + ": the renewal was paid, but the subscription "
                            + done.subscriptionId() + " was no longer active on that period. Check it.");
        }
        return Outcome.SUCCEEDED;
    }

    private Outcome declined(Attempt a, String code, String source, Set<String> from) {
        Boolean pastDue = TenantContext.runAs(a.tenantId(), () -> tx.execute(s -> {
            Attempt locked = lock(a.id(), from);
            if (locked == null) return null;
            jdbc.update("""
                    UPDATE billing_charge_attempts
                       SET status = 'declined', response_code = COALESCE(?, response_code), settled_at = now(),
                           settled_by = ?
                     WHERE id = ? AND status = ?
                    """, code, settledBy(source), a.id(), locked.status());
            UUID subId = jdbc.queryForObject("SELECT subscription_id FROM billing_periods WHERE id = ?", UUID.class,
                    a.periodId());
            OffsetDateTime start = jdbc.queryForObject("SELECT period_start FROM billing_periods WHERE id = ?",
                    OffsetDateTime.class, a.periodId());
            boolean moved = new BillingSubscriptionWriter(jdbc).markPastDue(a.tenantId(), subId, start);
            ObjectNode d = details(a.id(), a.ref(), a.amountMinor(), a.mode(), source);
            if (code != null) d.put("code", code);
            d.put("period_id", a.periodId().toString());
            d.put("past_due", moved);
            ledger(a.tenantId(), subId, "renewal_declined", source, d);
            if (moved) queuePaymentFailed(a.tenantId(), subId, a.amountMinor(), a.mode(), "declined", a.paymentMethodId());
            return moved;
        }));
        if (pastDue == null) return Outcome.NOTHING;
        log.info("billing renewal declined tenant={} attempt={} code={} past_due={} source={}", a.tenantId(), a.id(),
                code, pastDue, source);
        return Outcome.DECLINED;
    }

    /**
     * Kashier took no money (never sent, or a request rejected on our side): 'failed', subscription untouched — the
     * next daily run tries again with a NEW reference. The {@code failedCap}-th such failure in a row on one period
     * becomes 'needs_review' instead (which blocks the period until ops acts). 'rejected' alerts an operator.
     */
    private Outcome failed(Attempt a, String reason, String code, String source, Set<String> from) {
        record Done(boolean review, int failures) {}
        Done done = TenantContext.runAs(a.tenantId(), () -> tx.execute(s -> {
            Attempt locked = lock(a.id(), from);
            if (locked == null) return null;
            int prior = jdbc.queryForObject("SELECT count(*) FROM billing_charge_attempts WHERE period_id = ? "
                    + "AND id <> ? AND status = 'failed'", Integer.class, a.periodId(), a.id());
            int failures = prior + 1;
            boolean review = failures >= settings.failedCap();
            String stored = safeCode(reason + (code == null ? "" : ":" + code));
            if (review) {
                jdbc.update("UPDATE billing_charge_attempts SET status = 'needs_review', response_code = ? "
                        + "WHERE id = ? AND status = ?", stored, a.id(), locked.status());
            } else {
                jdbc.update("UPDATE billing_charge_attempts SET status = 'failed', response_code = ?, settled_at = now(), "
                        + "settled_by = ? WHERE id = ? AND status = ?",
                        stored, settledBy(source), a.id(), locked.status());
            }
            ObjectNode d = details(a.id(), a.ref(), a.amountMinor(), a.mode(), source);
            d.put("reason", reason);
            if (code != null) d.put("code", code);
            d.put("period_id", a.periodId().toString());
            d.put("failures_in_a_row", failures);
            ledger(a.tenantId(), subscriptionOf(a), review ? "renewal_needs_review" : "renewal_failed", source, d);
            return new Done(review, failures);
        }));
        if (done == null) return Outcome.NOTHING;
        log.warn("billing renewal {} tenant={} attempt={} reason={} code={} failures_in_a_row={} source={}",
                done.review() ? "needs review" : "failed", a.tenantId(), a.id(), reason, code, done.failures(), source);
        if (done.review()) {
            alerter.alert("Renewal needs review",
                    "tenant " + a.tenantId() + ", attempt " + a.id() + ": " + done.failures() + " renewal attempts in a row "
                            + "took no money (last: " + reason + (code == null ? "" : " " + code) + "). The period is "
                            + "blocked until ops resolves it; the subscription stays active.");
            return Outcome.NEEDS_REVIEW;
        }
        if ("rejected".equals(reason)) {
            alerter.alert("Renewal rejected by Kashier",
                    "tenant " + a.tenantId() + ", attempt " + a.id() + ": Kashier rejected the request (code "
                            + (code == null ? "none" : code) + ") — no money taken, subscription untouched. "
                            + "Tomorrow's run tries again with a new reference.");
        }
        return Outcome.FAILED;
    }

    private Outcome ambiguous(Attempt a, String code, String source) {
        Boolean done = TenantContext.runAs(a.tenantId(), () -> tx.execute(s -> {
            if (lock(a.id(), Set.of("pending")) == null) return false;
            jdbc.update("UPDATE billing_charge_attempts SET status = 'failed_ambiguous', "
                    + "response_code = COALESCE(?, response_code) WHERE id = ? AND status = 'pending'", code, a.id());
            ObjectNode d = details(a.id(), a.ref(), a.amountMinor(), a.mode(), source);
            if (code != null) d.put("code", code);
            ledger(a.tenantId(), subscriptionOf(a), "renewal_ambiguous", source, d);
            return true;
        }));
        if (!Boolean.TRUE.equals(done)) return Outcome.NOTHING;
        log.warn("billing renewal ambiguous tenant={} attempt={} code={} — never re-sent, the reconciler checks it",
                a.tenantId(), a.id(), code);
        return Outcome.AMBIGUOUS;
    }

    private Outcome needsReview(Attempt a, List<String> fields, String source, Set<String> from) {
        Boolean done = TenantContext.runAs(a.tenantId(), () -> tx.execute(s -> {
            if (lock(a.id(), from) == null) return false;
            jdbc.update("UPDATE billing_charge_attempts SET status = 'needs_review' WHERE id = ? "
                    + "AND status IN ('pending', 'failed_ambiguous')", a.id());
            ObjectNode d = details(a.id(), a.ref(), a.amountMinor(), a.mode(), source);
            fields.forEach(d.putArray("fields")::add);
            ledger(a.tenantId(), subscriptionOf(a), "renewal_needs_review", source, d);
            return true;
        }));
        if (!Boolean.TRUE.equals(done)) return Outcome.NOTHING;
        log.warn("billing renewal needs review tenant={} attempt={} fields={} — left for ops", a.tenantId(), a.id(), fields);
        alerter.alert("Renewal needs review",
                "tenant " + a.tenantId() + ", attempt " + a.id() + ": " + String.join(", ", fields)
                        + ". Never charged again automatically; the subscription stays active until ops resolves it.");
        return Outcome.NEEDS_REVIEW;
    }

    // ── ops resolve (S5.1) ─────────────────────────────────────────────────────

    /** Statuses an ops resolve may act on. */
    static final Set<String> RESOLVABLE = Set.of("failed_ambiguous", "needs_review");
    /** An attempt must have been sent at least this long ago before ops may resolve it. */
    static final java.time.Duration RESOLVE_MIN_AGE = java.time.Duration.ofMinutes(30);
    static final String OPS_NOT_CHARGED = "ops_resolved_not_charged";

    /**
     * The answer of {@link #opsResolve}. {@code refusal} set = nothing was changed (and, for refusals before the
     * lookup, Kashier was not called). {@code found} / {@code action} describe what Kashier said and what was (or, on a
     * dry run, would be) done; {@code statusAfter} is the attempt's status after an applied resolve.
     */
    public record OpsResolution(String refusal, UUID tenantId, String statusBefore, Map<String, Object> found,
                                String action, String statusAfter, boolean applied) {
        static OpsResolution refused(String code, UUID tenantId, String status) {
            return new OpsResolution(code, tenantId, status, null, null, null, false);
        }
    }

    /**
     * Ops resolve of ONE stuck renewal attempt (failed_ambiguous / needs_review, sent ≥ 30 min ago). ALWAYS a fresh
     * exact-reference lookup at call time — the decision comes from Kashier, never from the caller:
     * <ul>
     *   <li>captured → the normal settle (succeeded, period paid, subscription advanced) — or needs_review when the order
     *       differs (an attempt already in review then stays as it is);</li>
     *   <li>order FAILED → the normal decline / rejected path;</li>
     *   <li>NOT_FOUND → 'failed' with reason {@value #OPS_NOT_CHARGED}, settled by ops; the period stays open, the
     *       subscription is untouched, the in-flight slot is freed (the next run claims the period with a new
     *       reference); one ledger row, actor ops;</li>
     *   <li>lookup ambiguous / failed, order still in progress → refused, nothing changed.</li>
     * </ul>
     * {@code apply} false: the same lookup and decision, nothing written. Never calls payWithToken.
     */
    public OpsResolution opsResolve(UUID tenantId, UUID attemptId, boolean apply) {
        if (!provider.available()) return OpsResolution.refused("KASHIER_OFF", tenantId, null);
        Attempt a = TenantContext.runAs(tenantId, () -> tx.execute(s -> loadAttempt(attemptId)));
        if (a == null) return OpsResolution.refused("NOT_A_RENEWAL_ATTEMPT", tenantId, null);
        String refusal = resolveRefusal(a);
        if (refusal != null) return OpsResolution.refused(refusal, tenantId, a.status());

        KashierClient.OrderLookup lookup;
        try {
            lookup = kashier.orderByReference(a.ref());   // fresh, exact reference, no transaction open
        } catch (RuntimeException e) {
            log.warn("billing ops resolve: lookup failed tenant={} attempt={} error={}", tenantId, attemptId,
                    e.getClass().getSimpleName());
            return OpsResolution.refused("LOOKUP_FAILED", tenantId, a.status());
        }
        Map<String, Object> found = new java.util.LinkedHashMap<>();
        found.put("lookup", lookup == null ? "NONE" : lookup.outcome().name());
        if (lookup == null || lookup.outcome() == KashierClient.LookupOutcome.AMBIGUOUS) {
            return new OpsResolution("LOOKUP_AMBIGUOUS", tenantId, a.status(), found, null, null, false);
        }

        if (lookup.outcome() == KashierClient.LookupOutcome.NOT_FOUND || lookup.order() == null) {
            String action = "mark_failed_not_charged";
            if (!apply) return new OpsResolution(null, tenantId, a.status(), found, action, null, false);
            boolean done = markNotCharged(a);
            return result(tenantId, a, found, done ? action : "none_changed_concurrently", done);
        }

        KashierClient.OrderInfo order = lookup.order();
        found.put("orderStatus", order.status());
        found.put("amountMinor", order.amountMinor());
        found.put("capturedMinor", order.capturedMinor());
        found.put("currency", order.currency());
        found.put("transactions", order.transactions().size());
        Verdict v = judge(a, order, null);
        found.put("verdict", v.kind().name());
        if (!v.fields().isEmpty()) found.put("differs", v.fields());
        if (v.code() != null) found.put("code", v.code());
        String action = switch (v.kind()) {
            case CAPTURED -> "settle_succeeded";
            case CAPTURED_MISMATCH -> "needs_review".equals(a.status()) ? "none_still_needs_review" : "needs_review";
            case CARD_DECLINED -> "declined";
            case REJECTED -> "failed_rejected";
            case IN_PROGRESS -> null;
        };
        if (action == null) return new OpsResolution("ORDER_IN_PROGRESS", tenantId, a.status(), found, null, null, false);
        if (!apply || action.startsWith("none_")) {
            return new OpsResolution(null, tenantId, a.status(), found, action, null, false);
        }
        Outcome o = apply(a, v, "ops_resolve", Set.of(a.status()));
        boolean done = o != Outcome.NOTHING;
        return result(tenantId, a, found, done ? action : "none_changed_concurrently", done);
    }

    private OpsResolution result(UUID tenantId, Attempt a, Map<String, Object> found, String action, boolean applied) {
        Attempt now = TenantContext.runAs(tenantId, () -> tx.execute(s -> loadAttempt(a.id())));
        log.info("billing ops resolve tenant={} attempt={} from={} lookup={} action={} now={}", tenantId, a.id(),
                a.status(), found.get("lookup"), action, now == null ? null : now.status());
        return new OpsResolution(null, tenantId, a.status(), found, action, now == null ? null : now.status(), applied);
    }

    /** Null when the attempt may be resolved; else why not. Checked before any Kashier call. */
    private String resolveRefusal(Attempt a) {
        if (!RESOLVABLE.contains(a.status())) return "WRONG_STATUS";
        if (a.sendStartedAt() == null) return "NEVER_SENT";
        if (a.sendStartedAt().isAfter(OffsetDateTime.now(ZoneOffset.UTC).minus(RESOLVE_MIN_AGE))) return "TOO_RECENT";
        if (!runningMode().equals(a.mode())) return "MODE_MISMATCH";
        return null;
    }

    /** Kashier has no order for the reference: nothing was charged. Guarded on the status the resolve saw. */
    private boolean markNotCharged(Attempt a) {
        Boolean done = TenantContext.runAs(a.tenantId(), () -> tx.execute(s -> {
            Attempt locked = lock(a.id(), Set.of(a.status()));
            if (locked == null || resolveRefusal(locked) != null) return false;
            int n = jdbc.update("""
                    UPDATE billing_charge_attempts
                       SET status = 'failed', response_code = ?, settled_at = now(), settled_by = 'ops'
                     WHERE id = ? AND status = ?
                    """, OPS_NOT_CHARGED, a.id(), locked.status());
            if (n != 1) return false;
            ObjectNode d = details(a.id(), a.ref(), a.amountMinor(), a.mode(), "ops_resolve");
            d.put("reason", OPS_NOT_CHARGED);
            d.put("from_status", locked.status());
            d.put("lookup", "NOT_FOUND");
            d.put("period_id", a.periodId().toString());
            ledger(a.tenantId(), subscriptionOf(a), "renewal_ops_resolved", "ops_resolve", d);
            return true;
        }));
        return Boolean.TRUE.equals(done);
    }

    // ── S6a: "Pay now" on the saved card ───────────────────────────────────────

    /**
     * S6a — the owner's "Pay now" on the SAVED card for a {@code past_due} subscription: ONE new 'renewal' attempt on
     * the declined period (a NEW reference, {@code created_by} = the owner), through the same claim-before-call path as
     * the daily run (claim committed → send_started_at stamped → ONE payWithToken, no transaction open → the same
     * classification and settle). Paid → the subscription is active again on the same anchor. Declined again → it stays
     * past_due, the 03:00 time does not move. At most {@code daily-cap} (3) owner tries per declined period per Cairo
     * day. Throws {@link BillingException} when refused (nothing written, Kashier not called).
     */
    public Outcome payNow(UUID tenantId, UUID userId) {
        return payNow(tenantId, userId, null);
    }

    /**
     * Super admin A5b — "Retry the failed charge now" on the merchant's behalf: exactly the owner's Pay now (same claim,
     * same ONE payWithToken, same settle, same daily cap — an admin try counts toward it), recorded with the admin actor
     * ({@code created_by} stays NULL: it only ever holds a merchant user id). Throws {@link BillingException} when refused.
     */
    public Outcome payNow(UUID tenantId, BillingActor actor) {
        if (actor == null) throw new IllegalArgumentException("actor");
        return payNow(tenantId, null, actor);
    }

    private Outcome payNow(UUID tenantId, UUID userId, BillingActor actor) {
        if (!provider.available()) throw new BillingException(BillingException.Code.PAY_NOW_UNAVAILABLE);
        // No-save-card fallback: no saved-card charge while KASHIER_SAVE_CARD_ENABLED is false (the screen hides it).
        if (!provider.config().saveCardEnabled()) throw new BillingException(BillingException.Code.PAY_NOW_UNAVAILABLE);
        String mode = runningMode();
        UUID attemptId = TenantContext.runAs(tenantId, () -> tx.execute(s -> claimPayNow(tenantId, userId, actor, mode)));
        log.info("billing pay now claimed tenant={} attempt={}{}", tenantId, attemptId, actor == null ? "" : " by admin");
        return send(tenantId, attemptId, actor == null ? "pay_now" : "pay_now_admin");
    }

    /** What a Pay now would charge right now — the same checks as the claim, nothing written. */
    public record PayNowCheck(UUID subscriptionId, UUID periodId, long amountMinor, String planCode, String interval,
                              OffsetDateTime periodStart, OffsetDateTime periodEnd, long triesToday, int dailyCap,
                              UUID paymentMethodId) {}

    /**
     * A5b — the dry run of a Pay now (caller's transaction + tenant context, read only): the declined period, its amount,
     * today's tries. Throws {@link BillingException} with the refusal Pay now would give (the switches are the caller's).
     */
    public PayNowCheck payNowCheck(UUID tenantId) {
        if (!provider.available()) throw new BillingException(BillingException.Code.PAY_NOW_UNAVAILABLE);
        return payNowState(tenantId, runningMode());
    }

    private PayNowCheck payNowState(UUID tenantId, String mode) {
        List<UUID> subIds = jdbc.queryForList("SELECT id FROM billing_subscriptions WHERE tenant_id = ?", UUID.class,
                tenantId);
        Sub sub = subIds.isEmpty() ? null : loadSub(tenantId, subIds.get(0));
        if (sub == null || !"past_due".equals(sub.state())) throw new BillingException(BillingException.Code.NOT_PAST_DUE);
        if (!mode.equals(sub.mode()) || sub.periodEnd() == null) {
            throw new BillingException(BillingException.Code.PAY_NOW_UNAVAILABLE);
        }
        Map<String, Object> period = declinedPeriod(jdbc, tenantId, sub.id(), sub.periodEnd());
        if (period == null) throw new BillingException(BillingException.Code.PAY_NOW_UNAVAILABLE);
        UUID periodId = (UUID) period.get("id");
        // Today's tries: the owner's (created_by) and an admin's (A5b, recorded by its pay_now_claimed ledger row).
        Map<String, Object> counts = jdbc.queryForMap("""
                SELECT count(*) FILTER (WHERE status IN ('pending', 'failed_ambiguous', 'needs_review')) AS in_flight,
                       count(*) FILTER (WHERE status = 'succeeded') AS succeeded,
                       count(*) FILTER (WHERE kind = 'renewal' AND created_at >= ?
                                          AND (created_by IS NOT NULL OR EXISTS (
                                               SELECT 1 FROM billing_events e
                                                WHERE e.tenant_id = a.tenant_id AND e.type = 'pay_now_claimed'
                                                  AND e.actor_type = 'admin'
                                                  AND e.details ->> 'attempt_id' = a.id::text))) AS owner_tries_today
                  FROM billing_charge_attempts a WHERE period_id = ?
                """, cairoDayStart(java.time.Instant.now()), periodId);
        if (((Number) counts.get("in_flight")).longValue() > 0 || ((Number) counts.get("succeeded")).longValue() > 0) {
            throw new BillingException(BillingException.Code.PAYMENT_IN_PROGRESS);
        }
        long tries = ((Number) counts.get("owner_tries_today")).longValue();
        if (tries >= recovery.payNowDailyCap()) throw new BillingException(BillingException.Code.PAY_NOW_LIMIT);
        List<UUID> pm = jdbc.queryForList("SELECT id FROM billing_payment_methods WHERE tenant_id = ? AND mode = ? "
                + "AND status = 'active'", UUID.class, tenantId, sub.mode());
        if (pm.isEmpty()) throw new BillingException(BillingException.Code.NO_SAVED_CARD);
        List<String> customer = jdbc.queryForList("SELECT customer_reference FROM billing_customers WHERE tenant_id = ? "
                + "AND mode = ?", String.class, tenantId, sub.mode());
        if (customer.isEmpty()) throw new BillingException(BillingException.Code.PAY_NOW_UNAVAILABLE);
        return new PayNowCheck(sub.id(), periodId, ((Number) period.get("amount_minor")).longValue(),
                (String) period.get("plan_code"), (String) period.get("interval"),
                odtOf(period.get("period_start")), odtOf(period.get("period_end")), tries,
                recovery.payNowDailyCap(), pm.get(0));
    }

    private static OffsetDateTime odtOf(Object v) {
        if (v == null) return null;
        if (v instanceof OffsetDateTime o) return o;
        if (v instanceof java.sql.Timestamp t) return t.toInstant().atOffset(ZoneOffset.UTC);
        throw new IllegalStateException("unexpected timestamp type " + v.getClass().getSimpleName());
    }

    private UUID claimPayNow(UUID tenantId, UUID userId, BillingActor actor, String mode) {
        jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", tenantId + ":billing-checkout");
        if (actor != null && actor.alreadyApplied(jdbc, tenantId)) {
            throw new BillingException(BillingException.Code.PAYMENT_IN_PROGRESS);
        }
        PayNowCheck c = payNowState(tenantId, mode);
        String subMode = mode;
        UUID attemptId = UUID.randomUUID();
        String ref = MerchantOrderIds.generate(tenantId, attemptId);
        try {
            jdbc.update("""
                    INSERT INTO billing_charge_attempts
                        (id, tenant_id, period_id, kind, merchant_order_id, amount_minor, mode, status, plan_code,
                         interval, plan_version, payment_method_id, created_by)
                    SELECT ?, ?, ?, 'renewal', ?, ?, ?, 'pending', plan_code, interval, plan_version, ?, ?
                      FROM billing_periods WHERE id = ?
                    """, attemptId, tenantId, c.periodId(), ref, c.amountMinor(), subMode, c.paymentMethodId(), userId,
                    c.periodId());
        } catch (DuplicateKeyException e) {
            throw new BillingException(BillingException.Code.PAYMENT_IN_PROGRESS);
        }
        ObjectNode det = details(attemptId, ref, c.amountMinor(), subMode, actor == null ? "pay_now" : "pay_now_admin");
        det.put("period_id", c.periodId().toString());
        det.put("payment_method_id", c.paymentMethodId().toString());
        if (actor != null) {
            actor.ledger(jdbc, tenantId, c.subscriptionId(), "pay_now_claimed", det);
        } else {
            jdbc.update("INSERT INTO billing_events (tenant_id, subscription_id, type, actor_type, actor_id, details) "
                    + "VALUES (?, ?, 'pay_now_claimed', 'user', ?, ?::jsonb)", tenantId, c.subscriptionId(), userId,
                    det.toString());
        }
        return attemptId;
    }

    /**
     * A5b — the renewal reached a complimentary period: the subscription moves onto it exactly like a paid renewal
     * ({@link BillingSubscriptionWriter#advanceRenewal}, guarded on the period end, anchor unchanged) — the plan stays the
     * subscription's own (a scheduled change waits for the next boundary). Ledger {@code complimentary_period_started}.
     * A renewal dry run only logs it.
     */
    private Decision complimentary(Sub sub, Map<String, Object> period, String source, boolean dryRun) {
        if (!sub.id().equals(period.get("subscription_id"))) return skip(sub, "period_conflict", source, dryRun);
        OffsetDateTime end = jdbc.queryForObject("SELECT period_end FROM billing_periods WHERE id = ?",
                OffsetDateTime.class, period.get("id"));
        if (dryRun) {
            log.info("billing renewal DRY RUN tenant={} subscription={} would start complimentary period {} → {} source={}",
                    sub.tenantId(), sub.id(), sub.periodEnd(), end, source);
            return new Decision(Outcome.NOTHING, null, null);
        }
        if (!new BillingSubscriptionWriter(jdbc).advanceRenewal(sub.tenantId(), sub.id(), sub.periodEnd(), end)) {
            return skip(sub, "period_conflict", source, dryRun);
        }
        ObjectNode d = JSON.createObjectNode();
        d.put("period_id", period.get("id").toString());
        d.put("period_start", sub.periodEnd().toInstant().toString());
        d.put("period_end", end.toInstant().toString());
        d.put("plan_code", sub.planCode());
        d.put("interval", sub.interval());
        d.put("source", source);
        jdbc.update("INSERT INTO billing_events (tenant_id, subscription_id, type, actor_type, details) "
                + "VALUES (?, ?, 'complimentary_period_started', 'system', ?::jsonb)", sub.tenantId(), sub.id(),
                d.toString());
        log.info("billing renewal complimentary tenant={} subscription={} period {} → {} source={}", sub.tenantId(),
                sub.id(), sub.periodEnd(), end, source);
        return new Decision(Outcome.COMPLIMENTARY, "complimentary", null);
    }

    /** Start of the Cairo calendar day containing {@code now}. */
    static OffsetDateTime cairoDayStart(java.time.Instant now) {
        return now.atZone(BillingPeriods.CAIRO).toLocalDate().atStartOfDay(BillingPeriods.CAIRO).toOffsetDateTime();
    }

    /**
     * The period a past_due subscription owes: the one starting at its current period's end, still 'open', with a
     * declined attempt. Null when there is none (e.g. a chargeback made it past_due — Pay now doesn't apply). In the
     * caller's transaction.
     */
    public static Map<String, Object> declinedPeriod(JdbcTemplate jdbc, UUID tenantId, UUID subscriptionId,
                                                     OffsetDateTime start) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT p.id, p.amount_minor, p.plan_code, p.interval, p.plan_version, p.period_start, p.period_end
                  FROM billing_periods p
                 WHERE p.tenant_id = ? AND p.subscription_id = ? AND p.period_start = ? AND p.status = 'open'
                   AND EXISTS (SELECT 1 FROM billing_charge_attempts a WHERE a.period_id = p.id AND a.status = 'declined')
                """, tenantId, subscriptionId, start);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** Inside the decline's transaction: the owners' "payment failed" notice (once per subscription + past_due_since). */
    private void queuePaymentFailed(UUID tenantId, UUID subId, long amountMinor, String mode, String reason, UUID pmId) {
        Map<String, Object> sub = jdbc.queryForMap("SELECT plan_code, interval, past_due_since FROM billing_subscriptions "
                + "WHERE id = ?", subId);
        java.time.Instant since = toInstant(sub.get("past_due_since"));
        ObjectNode p = JSON.createObjectNode();
        p.put("reason", reason);
        p.put("plan_code", (String) sub.get("plan_code"));
        p.put("interval", (String) sub.get("interval"));
        p.put("amount_minor", amountMinor);
        p.put("downgrade_at", BillingDowngrade.downgradeAt(since, recovery.downgradeMinGrace()).toString());
        if (pmId != null) {
            jdbc.queryForList("SELECT brand, last4 FROM billing_payment_methods WHERE id = ? AND tenant_id = ?", pmId,
                    tenantId).stream().findFirst().ifPresent(c -> {
                        if (c.get("brand") != null) p.put("card_brand", (String) c.get("brand"));
                        if (c.get("last4") != null) p.put("card_last4", (String) c.get("last4"));
                    });
        }
        notices.queue(tenantId, "payment_failed", subId + ":" + since, mode, p);
    }

    private static java.time.Instant toInstant(Object v) {
        if (v instanceof java.sql.Timestamp t) return t.toInstant();
        if (v instanceof OffsetDateTime o) return o.toInstant();
        throw new IllegalStateException("unexpected timestamp type");
    }

    // ── reconciler entry points ────────────────────────────────────────────────

    /**
     * A claimed attempt the sender never stamped (crash between the claim and the send: 'pending', send_started_at
     * NULL): provably never sent.
     */
    public Outcome failNeverSent(UUID tenantId, UUID attemptId) {
        if (!provider.available()) return Outcome.NOTHING;
        Attempt a = TenantContext.runAs(tenantId, () -> tx.execute(s -> loadAttempt(attemptId)));
        if (a == null || !"pending".equals(a.status()) || a.sendStartedAt() != null || !runningMode().equals(a.mode())) {
            return Outcome.NOTHING;
        }
        return failed(a, "not_sent", "never_sent", "reconcile", Set.of("pending"));
    }

    // ── helpers ────────────────────────────────────────────────────────────────

    private void touch(Attempt a) {
        TenantContext.runAs(a.tenantId(), () -> tx.execute(s -> jdbc.update("UPDATE billing_charge_attempts "
                + "SET reconcile_checks = reconcile_checks + 1, last_checked_at = now() "
                + "WHERE id = ? AND status IN ('pending', 'failed_ambiguous')", a.id())));
    }

    private UUID subscriptionOf(Attempt a) {
        return jdbc.queryForObject("SELECT subscription_id FROM billing_periods WHERE id = ?", UUID.class, a.periodId());
    }

    private Sub loadSub(UUID tenantId, UUID subscriptionId) {
        List<Sub> rows = jdbc.query("""
                SELECT id, tenant_id, state, mode, plan_code, interval, plan_version, current_period_start,
                       current_period_end, anchor_at, cancel_at_period_end, scheduled_plan_code, scheduled_interval,
                       scheduled_plan_version
                  FROM billing_subscriptions WHERE id = ? AND tenant_id = ? FOR UPDATE
                """, (rs, i) -> new Sub(rs.getObject("id", UUID.class), rs.getObject("tenant_id", UUID.class),
                rs.getString("state"), rs.getString("mode"), rs.getString("plan_code"), rs.getString("interval"),
                rs.getInt("plan_version"), rs.getObject("current_period_start", OffsetDateTime.class),
                rs.getObject("current_period_end", OffsetDateTime.class), rs.getObject("anchor_at", OffsetDateTime.class),
                rs.getBoolean("cancel_at_period_end"), rs.getString("scheduled_plan_code"),
                rs.getString("scheduled_interval"), (Integer) rs.getObject("scheduled_plan_version")), subscriptionId,
                tenantId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static final String ATTEMPT_COLUMNS = """
            id, tenant_id, period_id, status, mode, amount_minor, currency, merchant_order_id, transaction_id,
            kashier_order_id, send_started_at, created_at, payment_method_id
            """;

    private Attempt loadAttempt(UUID attemptId) {
        return oneAttempt("SELECT " + ATTEMPT_COLUMNS + " FROM billing_charge_attempts WHERE id = ? AND kind = 'renewal'",
                attemptId);
    }

    private Attempt lock(UUID attemptId, Set<String> statuses) {
        Attempt a = oneAttempt("SELECT " + ATTEMPT_COLUMNS + " FROM billing_charge_attempts WHERE id = ? "
                + "AND kind = 'renewal' FOR UPDATE", attemptId);
        return a != null && statuses.contains(a.status()) ? a : null;
    }

    private Attempt oneAttempt(String sql, UUID attemptId) {
        List<Attempt> rows = jdbc.query(sql, (rs, i) -> new Attempt(rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class), rs.getObject("period_id", UUID.class), rs.getString("status"),
                rs.getString("mode"), rs.getLong("amount_minor"), rs.getString("currency"),
                rs.getString("merchant_order_id"), rs.getString("transaction_id"), rs.getString("kashier_order_id"),
                rs.getObject("send_started_at", OffsetDateTime.class), rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("payment_method_id", UUID.class)), attemptId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static String settledBy(String source) {
        return source != null && source.startsWith("ops") ? "ops" : "system";
    }

    private static String safeCode(String s) {
        String c = s.replaceAll("[^A-Za-z0-9_.:-]", "_");
        return c.length() > 100 ? c.substring(0, 100) : c;
    }

    private static ObjectNode details(UUID attemptId, String ref, long amountMinor, String mode, String source) {
        ObjectNode d = JSON.createObjectNode();
        d.put("attempt_id", attemptId.toString());
        d.put("merchant_order_id", ref);
        d.put("amount_minor", amountMinor);
        d.put("mode", mode);
        d.put("source", source);
        return d;
    }

    private void ledger(UUID tenantId, UUID subscriptionId, String type, String source, ObjectNode details) {
        String actor = source != null && source.startsWith("ops") ? "ops" : "system";
        jdbc.update("INSERT INTO billing_events (tenant_id, subscription_id, type, actor_type, details) "
                + "VALUES (?, ?, ?, ?, ?::jsonb)", tenantId, subscriptionId, type, actor, details.toString());
    }
}
