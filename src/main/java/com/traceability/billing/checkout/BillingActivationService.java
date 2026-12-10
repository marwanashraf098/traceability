package com.traceability.billing.checkout;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.traceability.billing.BillingCardCipher;
import com.traceability.billing.BillingPeriods;
import com.traceability.billing.BillingSubscriptionWriter;
import com.traceability.billing.kashier.KashierClient;
import com.traceability.billing.kashier.KashierProvider;
import com.traceability.billing.receipt.BillingReceipts;
import com.traceability.billing.recovery.BillingTokenDeleteJob;
import com.traceability.tenancy.TenantContext;
import org.jobrunr.scheduling.JobScheduler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Kashier S4 — settles ONE pending first-payment attempt. The only path that turns a payment into a subscription.
 * Called by {@link BillingActivationJob} — enqueued by the webhook read-back (a CONFIRMED pay/SUCCESS for this
 * attempt) and by {@link BillingAttemptSweepJob} (lost webhooks, expired sessions). The browser's return from Kashier
 * never reaches this class.
 *
 * <ol>
 *   <li>Load the attempt (runAs tenant, short read). Not a pending 'first' attempt, or saved in another Kashier mode
 *       than the running one → nothing.</li>
 *   <li>Ask Kashier with NO transaction open: {@code GET sessions/:id/payment} — the ONLY source of the card token and
 *       agreement id.</li>
 *   <li>PAID with the attempt's reference and EXACT amount and a card → ONE transaction, guarded by
 *       {@code status = 'pending'} (FOR UPDATE): card saved encrypted (BillingCardCipher), subscription active
 *       (BillingSubscriptionWriter), first period 'paid', attempt 'succeeded', ledger rows. A re-run finds the attempt
 *       no longer pending and changes nothing.</li>
 *   <li>PAID but something differs (reference, amount, no card, already subscribed) → 'needs_review', WARN with field
 *       names only, ledger row — left for ops. Never activated.</li>
 *   <li>Not paid: still open → nothing (asked again later). Session over (expired, or Kashier says FAILED) → the order
 *       is looked up by its exact reference first: captured → 'needs_review'; else 'declined' (a try was declined) or
 *       'expired'.</li>
 * </ol>
 * The token and agreement id live only in this method's memory and in the encrypted columns: never logged, never a
 * job argument, never returned.
 */
@Component
public class BillingActivationService {

    private static final Logger log = LoggerFactory.getLogger(BillingActivationService.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> SESSION_OVER = Set.of("FAILED", "EXPIRED", "CANCELLED", "CANCELED");

    /** HELD: a card check that waits for an in-flight renewal / proration (stays pending; the sweep asks again). */
    public enum Outcome { NOTHING, WAITING, ACTIVATED, NEEDS_REVIEW, DECLINED, EXPIRED, FAILED, HELD }

    record Attempt(UUID id, UUID tenantId, String status, String mode, long amountMinor, String currency,
                   String merchantOrderId, String sessionId, OffsetDateTime sessionExpiresAt, String planCode,
                   String interval, int planVersion, String lastFailureCode, OffsetDateTime createdAt, String kind,
                   UUID periodId) {
        boolean recovery() {
            return "recovery".equals(kind);
        }

        /** Change card: a 1.00 EGP card check that only saves a new card. */
        boolean cardVerify() {
            return "card_verify".equals(kind);
        }

        /** Ledger event names: a recovery ("Use another card") and a card check keep their own names. */
        String event(String firstName) {
            if (cardVerify()) {
                return "first_payment_needs_review".equals(firstName) ? "card_update_needs_review" : "card_update_failed";
            }
            if (!recovery()) return firstName;
            return switch (firstName) {
                case "checkout_expired" -> "recovery_checkout_expired";
                default -> firstName.replace("first_payment_", "recovery_payment_");
            };
        }
    }

    private final BillingKashier kashier;
    private final KashierProvider provider;
    private final BillingCardCipher cipher;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Duration expiryGrace;
    private final Duration sessionlessTimeout;
    private final BillingReceipts receipts;
    private JobScheduler jobs;

    /** S6a: the old card's token delete is enqueued after a recovery commits (optional: absent in slice tests). */
    /** Kashier S7b — the keep step / restore (optional: a hand-built instance has none). */
    private com.traceability.billing.keep.PlanKeepHook keepHook;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPlanKeepHook(com.traceability.billing.keep.PlanKeepHook keepHook) {
        this.keepHook = keepHook;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setJobs(JobScheduler jobs) {
        this.jobs = jobs;
    }

    public BillingActivationService(BillingKashier kashier, KashierProvider provider, BillingCardCipher cipher,
                                    JdbcTemplate jdbc, PlatformTransactionManager txm, BillingReceipts receipts,
                                    @Value("${traced.billing.checkout.expiry-grace-seconds:120}") long graceSeconds,
                                    @Value("${traced.billing.checkout.sessionless-timeout-seconds:300}") long sessionless) {
        this.kashier = kashier;
        this.provider = provider;
        this.cipher = cipher;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txm);
        this.expiryGrace = Duration.ofSeconds(graceSeconds);
        this.sessionlessTimeout = Duration.ofSeconds(sessionless);
        this.receipts = receipts;
    }

    public Outcome settle(UUID tenantId, UUID attemptId, String source) {
        if (!provider.available()) return Outcome.NOTHING;
        String runningMode = provider.config().mode().name().toLowerCase(Locale.ROOT);
        Attempt a = TenantContext.runAs(tenantId, () -> tx.execute(s -> load(attemptId)));
        if (a == null || !"pending".equals(a.status())) return Outcome.NOTHING;
        if (!runningMode.equals(a.mode())) {
            log.warn("billing first payment attempt={} tenant={} is {} mode, running {} — not touched",
                    attemptId, tenantId, a.mode(), runningMode);
            return Outcome.NOTHING;
        }
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);

        if (a.sessionId() == null) {
            // The session was never stored: nobody got a payment link for this reference, so it can't be paid.
            if (a.createdAt().plus(sessionlessTimeout).isBefore(now)) {
                return finish(a, "failed", "session_not_created", a.event("first_payment_failed"), source, List.of());
            }
            return Outcome.WAITING;
        }

        KashierClient.SessionPayment p = kashier.sessionPayment(a.sessionId());   // no transaction open here
        String status = p.status() == null ? "" : p.status().toUpperCase(Locale.ROOT);

        if ("PAID".equals(status)) {
            List<String> fields = new ArrayList<>();
            if (!a.merchantOrderId().equals(p.merchantOrderId())) fields.add("merchant_order_id");
            if (p.amountMinor() == null || p.amountMinor() != a.amountMinor()) fields.add("amount");
            // No card back is normal ONLY while KASHIER_SAVE_CARD_ENABLED is false (the session didn't ask to save
            // one) — for a first payment or a recovery. A Change card check always needs its card.
            if (p.credentials() == null && (a.cardVerify() || provider.config().saveCardEnabled())) fields.add("card");
            if (!fields.isEmpty()) return review(a, fields, source);
            return a.cardVerify() ? updateCard(a, p, source) : a.recovery() ? recover(a, p, source) : activate(a, p, source);
        }

        boolean over = SESSION_OVER.contains(status) || a.sessionExpiresAt().plus(expiryGrace).isBefore(now);
        if (!over) return Outcome.WAITING;

        KashierClient.OrderLookup order = kashier.orderByReference(a.merchantOrderId());   // no transaction open
        if (order.outcome() == KashierClient.LookupOutcome.AMBIGUOUS) return Outcome.WAITING;
        if (order.outcome() == KashierClient.LookupOutcome.FOUND && order.order() != null
                && ("CAPTURED".equals(order.order().status())
                    || (order.order().capturedMinor() != null && order.order().capturedMinor() > 0))) {
            return review(a, List.of("captured_but_session_not_paid"), source);
        }
        boolean declined = "FAILED".equals(status) || a.lastFailureCode() != null;
        return declined
                ? finish(a, "declined", a.lastFailureCode(), a.event("first_payment_declined"), source, List.of())
                : finish(a, "expired", null, a.event("checkout_expired"), source, List.of());
    }

    // ── writes ──────────────────────────────────────────────────────────────────

    private Outcome activate(Attempt a, KashierClient.SessionPayment p, String source) {
        Outcome o = TenantContext.runAs(a.tenantId(), () -> tx.execute(s -> {
            Attempt locked = lockPending(a.id());
            if (locked == null) return Outcome.NOTHING;
            String state = jdbc.queryForList(
                    "SELECT state FROM billing_subscriptions WHERE tenant_id = ? FOR UPDATE", String.class, a.tenantId())
                    .stream().findFirst().orElse(null);
            if ("active".equals(state) || "past_due".equals(state)) {
                markReview(a, List.of("already_subscribed"), source);
                return Outcome.NEEDS_REVIEW;
            }
            // No card (KASHIER_SAVE_CARD_ENABLED=false): no payment-method row, no card replaced.
            UUID pmId = p.credentials() == null ? null : UUID.randomUUID();
            String last4 = p.cardLast4() != null && p.cardLast4().matches("[0-9]{4}") ? p.cardLast4() : null;
            String brand = p.cardBrand() != null && p.cardBrand().length() <= 40 ? p.cardBrand() : null;
            if (pmId != null) {
                jdbc.update("UPDATE billing_payment_methods SET status = 'replaced' "
                        + "WHERE tenant_id = ? AND mode = ? AND status = 'active'", a.tenantId(), a.mode());
                jdbc.update("""
                        INSERT INTO billing_payment_methods
                            (id, tenant_id, mode, card_token_encrypted, agreement_id_encrypted, last4, brand, kashier_session_id,
                             exp_month, exp_year)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """, pmId, a.tenantId(), a.mode(),
                        cipher.encryptCardToken(a.tenantId(), pmId, a.mode(), p.credentials().cardToken()),
                        cipher.encryptAgreementId(a.tenantId(), pmId, a.mode(), p.credentials().agreementId()),
                        last4, brand, a.sessionId(), p.expMonth(), p.expYear());
            }

            OffsetDateTime start = jdbc.queryForObject("SELECT now()", OffsetDateTime.class).withOffsetSameInstant(ZoneOffset.UTC);
            // S5: the Cairo anchor calendar (BillingPeriods) — the same function every renewal uses.
            OffsetDateTime end = BillingPeriods.boundary(start, a.interval(), 1);
            UUID subId = new BillingSubscriptionWriter(jdbc).activateFirstPaid(a.tenantId(),
                    new BillingSubscriptionWriter.Plan(a.planCode(), a.interval(), a.planVersion()), a.mode(), start, end);
            if (subId == null) {
                markReview(a, List.of("already_subscribed"), source);
                return Outcome.NEEDS_REVIEW;
            }
            // S7b: a first paid plan — restore what it allows (and cancel a pending past-due keep step).
            if (keepHook != null) keepHook.upgraded(a.tenantId());
            UUID periodId = jdbc.queryForObject("""
                    INSERT INTO billing_periods
                        (tenant_id, subscription_id, period_start, period_end, plan_code, interval, plan_version,
                         amount_minor, status)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'paid') RETURNING id
                    """, UUID.class, a.tenantId(), subId, start, end, a.planCode(), a.interval(), a.planVersion(),
                    a.amountMinor());
            jdbc.update("""
                    UPDATE billing_charge_attempts
                       SET status = 'succeeded', period_id = ?, kashier_order_id = ?, transaction_id = ?,
                           payment_method_id = ?, settled_at = now(), settled_by = 'system'
                     WHERE id = ? AND status = 'pending'
                    """, periodId, p.kashierOrderId(), p.transactionId(), pmId, a.id());
            // S5b: the receipt, under a savepoint — a receipt problem never stops this payment being recorded.
            receipts.issueWithinSettle(s, a.tenantId(), a.id());

            ObjectNode paid = details(a, source);
            paid.put("period_id", periodId.toString());
            if (pmId != null) paid.put("payment_method_id", pmId.toString());
            else paid.put("card_saved", false);
            ledger(a.tenantId(), subId, "first_payment_succeeded", paid);
            if (pmId != null) {
                ObjectNode card = JSON.createObjectNode();
                card.put("payment_method_id", pmId.toString());
                card.put("mode", a.mode());
                if (last4 != null) card.put("last4", last4);
                if (brand != null) card.put("brand", brand);
                ledger(a.tenantId(), subId, "card_saved", card);
            }
            ObjectNode sub = JSON.createObjectNode();
            sub.put("plan_code", a.planCode());
            sub.put("interval", a.interval());
            sub.put("plan_version", a.planVersion());
            sub.put("mode", a.mode());
            sub.put("from_state", state == null ? "none" : state);
            sub.put("period_start", start.toString());
            sub.put("period_end", end.toString());
            ledger(a.tenantId(), subId, "subscription_activated", sub);
            return Outcome.ACTIVATED;
        }));
        if (o == Outcome.ACTIVATED) {
            log.info("billing first payment activated tenant={} attempt={} plan={}/{} mode={} source={}",
                    a.tenantId(), a.id(), a.planCode(), a.interval(), a.mode(), source);
        } else if (o == Outcome.NEEDS_REVIEW) {
            log.warn("billing first payment needs review tenant={} attempt={} fields=[already_subscribed] — left for ops",
                    a.tenantId(), a.id());
        }
        return o;
    }

    /**
     * S6a — "Use another card" paid: in ONE transaction (the tenant's billing lock, the attempt FOR UPDATE): the
     * subscription must still be past_due owing exactly this period (else needs_review — e.g. it already moved to Free);
     * the old active card → 'deleted' with {@code kashier_delete_requested_at}; the new card saved through the cipher;
     * the period 'paid'; the attempt succeeded; {@link BillingSubscriptionWriter#recoverFromPastDue} (same anchor, the
     * period advanced); the receipt (savepoint); ledger rows. After commit the old token's delete at Kashier is
     * enqueued — its failure never touches any of this.
     */
    private Outcome recover(Attempt a, KashierClient.SessionPayment p, String source) {
        UUID[] oldCard = new UUID[1];
        Outcome o = TenantContext.runAs(a.tenantId(), () -> tx.execute(s -> {
            jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", a.tenantId() + ":billing-checkout");
            Attempt locked = lockPending(a.id());
            if (locked == null) return Outcome.NOTHING;
            List<Map<String, Object>> subs = jdbc.queryForList("""
                    SELECT id, state, mode, current_period_end FROM billing_subscriptions WHERE tenant_id = ? FOR UPDATE
                    """, a.tenantId());
            Map<String, Object> period = jdbc.queryForList("""
                    SELECT id, subscription_id, period_start, period_end, status, amount_minor FROM billing_periods
                     WHERE id = ? AND tenant_id = ? FOR UPDATE
                    """, a.periodId(), a.tenantId()).stream().findFirst().orElse(null);
            List<String> fields = new ArrayList<>();
            Map<String, Object> sub = subs.isEmpty() ? null : subs.get(0);
            if (sub == null || !"past_due".equals(sub.get("state"))) fields.add("not_past_due");
            if (period == null || !"open".equals(period.get("status"))) fields.add("period_not_open");
            if (sub != null && period != null && !sub.get("id").equals(period.get("subscription_id"))) fields.add("period");
            if (sub != null && !a.mode().equals(sub.get("mode"))) fields.add("mode");
            if (period != null && ((Number) period.get("amount_minor")).longValue() != a.amountMinor()) fields.add("amount");
            OffsetDateTime start = period == null ? null : odt(period.get("period_start"));
            OffsetDateTime end = period == null ? null : odt(period.get("period_end"));
            if (sub != null && start != null && !start.toInstant().equals(odt(sub.get("current_period_end")).toInstant())) {
                fields.add("period_start");
            }
            if (!fields.isEmpty()) {
                markReview(a, fields, source);
                return Outcome.NEEDS_REVIEW;
            }
            UUID subId = (UUID) sub.get("id");
            // No card (KASHIER_SAVE_CARD_ENABLED=false): the period is paid, the saved card (if any) is left as it is —
            // nothing replaced, no token deleted.
            UUID pmId = p.credentials() == null ? null : UUID.randomUUID();
            String last4 = p.cardLast4() != null && p.cardLast4().matches("[0-9]{4}") ? p.cardLast4() : null;
            String brand = p.cardBrand() != null && p.cardBrand().length() <= 40 ? p.cardBrand() : null;
            if (pmId != null) {
                oldCard[0] = jdbc.queryForList("""
                        UPDATE billing_payment_methods
                           SET status = 'deleted', deleted_at = now(), kashier_delete_requested_at = now()
                         WHERE tenant_id = ? AND mode = ? AND status = 'active'
                        RETURNING id
                        """, UUID.class, a.tenantId(), a.mode()).stream().findFirst().orElse(null);
                jdbc.update("""
                        INSERT INTO billing_payment_methods
                            (id, tenant_id, mode, card_token_encrypted, agreement_id_encrypted, last4, brand, kashier_session_id,
                             exp_month, exp_year)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """, pmId, a.tenantId(), a.mode(),
                        cipher.encryptCardToken(a.tenantId(), pmId, a.mode(), p.credentials().cardToken()),
                        cipher.encryptAgreementId(a.tenantId(), pmId, a.mode(), p.credentials().agreementId()),
                        last4, brand, a.sessionId(), p.expMonth(), p.expYear());
            }
            jdbc.update("UPDATE billing_periods SET status = 'paid' WHERE id = ? AND status = 'open'", a.periodId());
            jdbc.update("""
                    UPDATE billing_charge_attempts
                       SET status = 'succeeded', kashier_order_id = ?, transaction_id = ?, payment_method_id = ?,
                           settled_at = now(), settled_by = 'system'
                     WHERE id = ? AND status = 'pending'
                    """, p.kashierOrderId(), p.transactionId(), pmId, a.id());
            BillingSubscriptionWriter writer = new BillingSubscriptionWriter(jdbc);
            boolean recovered = writer.recoverFromPastDue(a.tenantId(), subId, start, end);
            // S7a: the declined period was billed on a scheduled plan → the subscription takes it now.
            UUID scheduledBy = keepHook == null ? null : keepHook.scheduledBy(subId);
            boolean switched = recovered && writer.switchToPeriodPlan(a.tenantId(), subId, start);
            if (switched && keepHook != null) {
                keepHook.boundary(a.tenantId(), com.traceability.billing.keep.PlanKeep.TRIGGER_SCHEDULED_CHANGE,
                        start.toInstant(), scheduledBy);
            }
            receipts.issueWithinSettle(s, a.tenantId(), a.id());

            ObjectNode paid = details(a, source);
            paid.put("period_id", a.periodId().toString());
            if (pmId != null) paid.put("payment_method_id", pmId.toString());
            else paid.put("card_saved", false);
            paid.put("subscription_advanced", recovered);
            ledger(a.tenantId(), subId, "recovery_payment_succeeded", paid);
            if (pmId != null) {
                ObjectNode card = JSON.createObjectNode();
                card.put("payment_method_id", pmId.toString());
                card.put("mode", a.mode());
                if (last4 != null) card.put("last4", last4);
                if (brand != null) card.put("brand", brand);
                if (oldCard[0] != null) card.put("replaced_payment_method_id", oldCard[0].toString());
                ledger(a.tenantId(), subId, "card_saved", card);
            }
            ObjectNode r = details(a, source);
            r.put("period_id", a.periodId().toString());
            r.put("via", "another_card");
            ledger(a.tenantId(), subId, "subscription_recovered", r);
            if (switched) {
                ObjectNode c = details(a, source);
                c.put("period_id", a.periodId().toString());
                ledger(a.tenantId(), subId, "scheduled_change_applied", c);
            }
            if (oldCard[0] != null) afterCommitDeleteToken(a.tenantId(), oldCard[0]);
            return Outcome.ACTIVATED;
        }));
        if (o == Outcome.ACTIVATED) {
            log.info("billing recovery payment succeeded tenant={} attempt={} mode={} source={}", a.tenantId(), a.id(),
                    a.mode(), source);
        }
        return o;
    }

    /**
     * Change card — the 1.00 EGP card check was paid. ONE transaction (the tenant's billing lock, the attempt FOR
     * UPDATE):
     * <ul>
     *   <li><b>HELD</b> while a renewal or proration of the tenant is claimed or sending ('pending' /
     *       'failed_ambiguous'): it may be charging the OLD card, so nothing changes — the attempt stays pending and
     *       the sweep asks again. Swapping now would delete the token that charge is about to use.</li>
     *   <li>The subscription must still be active / past_due in the attempt's mode (else needs_review).</li>
     *   <li>The old active card → 'deleted' with {@code kashier_delete_requested_at}; the new card saved through the
     *       cipher; the attempt succeeded (payment_method_id = the new card); the 'card_check' receipt (savepoint);
     *       ledger {@code card_updated}. The subscription, its plan, anchor and periods are never touched.</li>
     * </ul>
     * After commit the old token's delete at Kashier is enqueued (BillingTokenDeletion waits while an open attempt
     * still names that card).
     */
    private Outcome updateCard(Attempt a, KashierClient.SessionPayment p, String source) {
        Outcome o = TenantContext.runAs(a.tenantId(), () -> tx.execute(s -> {
            jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", a.tenantId() + ":billing-checkout");
            Attempt locked = lockPending(a.id());
            if (locked == null) return Outcome.NOTHING;
            if (chargeInFlight(a.tenantId())) return Outcome.HELD;
            List<Map<String, Object>> subs = jdbc.queryForList(
                    "SELECT id, state, mode FROM billing_subscriptions WHERE tenant_id = ? FOR UPDATE", a.tenantId());
            Map<String, Object> sub = subs.isEmpty() ? null : subs.get(0);
            List<String> fields = new ArrayList<>();
            if (sub == null || !Set.of("active", "past_due").contains((String) sub.get("state"))) fields.add("not_active");
            else if (!a.mode().equals(sub.get("mode"))) fields.add("mode");
            if (!fields.isEmpty()) {
                markReview(a, fields, source);
                return Outcome.NEEDS_REVIEW;
            }
            UUID subId = (UUID) sub.get("id");
            UUID oldCard = jdbc.queryForList("""
                    UPDATE billing_payment_methods
                       SET status = 'deleted', deleted_at = now(), kashier_delete_requested_at = now()
                     WHERE tenant_id = ? AND mode = ? AND status = 'active'
                    RETURNING id
                    """, UUID.class, a.tenantId(), a.mode()).stream().findFirst().orElse(null);
            UUID pmId = UUID.randomUUID();
            String last4 = p.cardLast4() != null && p.cardLast4().matches("[0-9]{4}") ? p.cardLast4() : null;
            String brand = p.cardBrand() != null && p.cardBrand().length() <= 40 ? p.cardBrand() : null;
            jdbc.update("""
                    INSERT INTO billing_payment_methods
                        (id, tenant_id, mode, card_token_encrypted, agreement_id_encrypted, last4, brand, kashier_session_id,
                         exp_month, exp_year)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, pmId, a.tenantId(), a.mode(),
                    cipher.encryptCardToken(a.tenantId(), pmId, a.mode(), p.credentials().cardToken()),
                    cipher.encryptAgreementId(a.tenantId(), pmId, a.mode(), p.credentials().agreementId()),
                    last4, brand, a.sessionId(), p.expMonth(), p.expYear());
            jdbc.update("""
                    UPDATE billing_charge_attempts
                       SET status = 'succeeded', kashier_order_id = ?, transaction_id = ?, payment_method_id = ?,
                           settled_at = now(), settled_by = 'system'
                     WHERE id = ? AND status = 'pending'
                    """, p.kashierOrderId(), p.transactionId(), pmId, a.id());
            // The 1.00 EGP is kept: a 'card_check' receipt, under a savepoint (never blocks the card swap).
            receipts.issueWithinSettle(s, a.tenantId(), a.id());

            ObjectNode d = JSON.createObjectNode();
            d.put("attempt_id", a.id().toString());
            d.put("merchant_order_id", a.merchantOrderId());
            d.put("amount_minor", a.amountMinor());
            d.put("mode", a.mode());
            d.put("source", source);
            d.put("payment_method_id", pmId.toString());
            if (oldCard != null) d.put("replaced_payment_method_id", oldCard.toString());
            if (brand != null) d.put("brand", brand);
            if (last4 != null) d.put("last4", last4);
            ledger(a.tenantId(), subId, "card_updated", d);
            if (oldCard != null) afterCommitDeleteToken(a.tenantId(), oldCard);
            return Outcome.ACTIVATED;
        }));
        if (o == Outcome.ACTIVATED) {
            log.info("billing card updated tenant={} attempt={} mode={} source={}", a.tenantId(), a.id(), a.mode(), source);
        } else if (o == Outcome.HELD) {
            log.info("billing card update held tenant={} attempt={} — a renewal / proration is in flight; asked again later",
                    a.tenantId(), a.id());
        }
        return o;
    }

    /**
     * Change card's hold rule (inside the settle transaction, under the tenant's billing lock): a renewal or proration
     * of the tenant is claimed or sending — it names the card it will charge, so that card must stay.
     */
    static final String CHARGE_IN_FLIGHT_SQL = """
            SELECT EXISTS (SELECT 1 FROM billing_charge_attempts
                            WHERE tenant_id = ? AND kind IN ('renewal', 'proration')
                              AND status IN ('pending', 'failed_ambiguous'))
            """;

    private boolean chargeInFlight(UUID tenantId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(CHARGE_IN_FLIGHT_SQL, Boolean.class, tenantId));
    }

    private void afterCommitDeleteToken(UUID tenantId, UUID paymentMethodId) {
        if (jobs == null || !TransactionSynchronizationManager.isSynchronizationActive()) return;
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    BillingTokenDeleteJob.enqueue(jobs, tenantId, paymentMethodId);
                } catch (RuntimeException e) {
                    log.warn("billing recovery: token delete not enqueued (the sweep retries) tenant={} error={}",
                            tenantId, e.getClass().getSimpleName());
                }
            }
        });
    }

    private static OffsetDateTime odt(Object v) {
        if (v instanceof OffsetDateTime o) return o;
        if (v instanceof java.sql.Timestamp t) return t.toInstant().atOffset(ZoneOffset.UTC);
        throw new IllegalStateException("unexpected timestamp type");
    }

    private Outcome review(Attempt a, List<String> fields, String source) {
        Boolean done = TenantContext.runAs(a.tenantId(), () -> tx.execute(s -> {
            if (lockPending(a.id()) == null) return false;
            markReview(a, fields, source);
            return true;
        }));
        if (!Boolean.TRUE.equals(done)) return Outcome.NOTHING;
        log.warn("billing {} needs review tenant={} attempt={} fields={} — left for ops",
                a.cardVerify() ? "card update" : a.recovery() ? "recovery payment" : "first payment", a.tenantId(), a.id(), fields);
        return Outcome.NEEDS_REVIEW;
    }

    /** Inside a transaction, after {@link #lockPending}. needs_review is not settled (ops settles it). */
    private void markReview(Attempt a, List<String> fields, String source) {
        jdbc.update("UPDATE billing_charge_attempts SET status = 'needs_review' WHERE id = ? AND status = 'pending'", a.id());
        ObjectNode d = details(a, source);
        fields.forEach(d.putArray("fields")::add);
        ledger(a.tenantId(), null, a.event("first_payment_needs_review"), d);
    }

    private Outcome finish(Attempt a, String status, String code, String event, String source, List<String> fields) {
        Boolean done = TenantContext.runAs(a.tenantId(), () -> tx.execute(s -> {
            if (lockPending(a.id()) == null) return false;
            jdbc.update("""
                    UPDATE billing_charge_attempts
                       SET status = ?, response_code = COALESCE(?, response_code), settled_at = now(), settled_by = 'system'
                     WHERE id = ? AND status = 'pending'
                    """, status, code, a.id());
            ObjectNode d = details(a, source);
            if (a.cardVerify()) d.put("outcome", status);
            if (code != null) d.put("code", code);
            fields.forEach(d.putArray("fields")::add);
            ledger(a.tenantId(), null, event, d);
            return true;
        }));
        if (!Boolean.TRUE.equals(done)) return Outcome.NOTHING;
        log.info("billing {} {} tenant={} attempt={} source={}", a.cardVerify() ? "card update" : "first payment", status,
                a.tenantId(), a.id(), source);
        return switch (status) {
            case "declined" -> Outcome.DECLINED;
            case "expired" -> Outcome.EXPIRED;
            default -> Outcome.FAILED;
        };
    }

    // ── reads / helpers ─────────────────────────────────────────────────────────

    /** The kinds settled here: first payment, "Use another card" (recovery), Change card (card_verify). */
    static final String KINDS = "('first', 'recovery', 'card_verify')";

    private static final String COLUMNS = """
            id, tenant_id, status, mode, amount_minor, currency, merchant_order_id, kashier_session_id,
            session_expires_at, plan_code, interval, plan_version, last_failure_code, created_at, kind, period_id
            """;

    private Attempt load(UUID attemptId) {
        return one("SELECT " + COLUMNS + " FROM billing_charge_attempts WHERE id = ? AND kind IN " + KINDS, attemptId);
    }

    private Attempt lockPending(UUID attemptId) {
        return one("SELECT " + COLUMNS + " FROM billing_charge_attempts WHERE id = ? AND kind IN " + KINDS
                + " AND status = 'pending' FOR UPDATE", attemptId);
    }

    private Attempt one(String sql, UUID attemptId) {
        List<Attempt> rows = jdbc.query(sql, (rs, i) -> new Attempt(
                rs.getObject("id", UUID.class), rs.getObject("tenant_id", UUID.class), rs.getString("status"),
                rs.getString("mode"), rs.getLong("amount_minor"), rs.getString("currency"),
                rs.getString("merchant_order_id"), rs.getString("kashier_session_id"),
                rs.getObject("session_expires_at", OffsetDateTime.class), rs.getString("plan_code"),
                rs.getString("interval"), rs.getInt("plan_version"), rs.getString("last_failure_code"),
                rs.getObject("created_at", OffsetDateTime.class), rs.getString("kind"),
                rs.getObject("period_id", UUID.class)), attemptId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static ObjectNode details(Attempt a, String source) {
        ObjectNode d = JSON.createObjectNode();
        d.put("attempt_id", a.id().toString());
        d.put("merchant_order_id", a.merchantOrderId());
        d.put("amount_minor", a.amountMinor());
        d.put("plan_code", a.planCode());
        d.put("interval", a.interval());
        d.put("mode", a.mode());
        d.put("source", source);
        return d;
    }

    private void ledger(UUID tenantId, UUID subscriptionId, String type, ObjectNode details) {
        jdbc.update("INSERT INTO billing_events (tenant_id, subscription_id, type, actor_type, details) "
                + "VALUES (?, ?, ?, 'system', ?::jsonb)", tenantId, subscriptionId, type, details.toString());
    }
}
