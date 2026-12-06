package com.traceability.billing.webhook;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.traceability.billing.kashier.KashierClient.LookupOutcome;
import com.traceability.billing.kashier.KashierClient.OrderInfo;
import com.traceability.billing.kashier.KashierClient.OrderLookup;
import com.traceability.billing.kashier.KashierClient.OrderTransaction;
import com.traceability.billing.checkout.BillingActivationJob;
import com.traceability.billing.renewal.BillingRenewalAlerter;
import com.traceability.billing.renewal.BillingRenewalSettleJob;
import com.traceability.billing.kashier.MerchantOrderIds;
import com.traceability.tenancy.TenantContext;
import org.jobrunr.scheduling.JobScheduler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Kashier S3 — the read-back of one stored webhook. RECORDS ONLY: writes {@code billing_webhook_events.verify_result}
 * (+ {@code event}, {@code verified_at}) and ONE {@code billing_events} ledger row; never touches a subscription,
 * period or charge attempt.
 *
 * <ol>
 *   <li>Load the row under {@code runAs(tenant)} in a short read transaction; not 'pending' any more → done.</li>
 *   <li>Ask Kashier OUTSIDE any transaction: {@link KashierOrderLookup} (exact reference). A Kashier failure throws —
 *       the row stays 'pending' (JobRunr retries, then the sweeper re-enqueues).</li>
 *   <li>Compare Kashier's order with the webhook's SIGNED values: the transaction with that id exists, its status,
 *       its amount (else the order's), the order's currency, Kashier order id and response code, and the order's
 *       status agrees with the transaction (pay SUCCESS ⇒ CAPTURED / REFUNDED / PARTIALLY_REFUNDED; pay not SUCCESS ⇒
 *       none of those; refund SUCCESS ⇒ REFUNDED / PARTIALLY_REFUNDED).</li>
 *   <li>Write the result in a second short transaction, guarded by {@code verify_result = 'pending'} — so a re-run
 *       (retry, sweeper, duplicate job) writes nothing and adds no second ledger row.</li>
 * </ol>
 * confirmed → ledger {@code webhook_verified}; mismatch / not_found / ambiguous → ledger {@code webhook_mismatch}
 * (details.verify_result says which) + one WARN naming the differing fields (never a value, token or key) — left
 * for ops.
 *
 * <p><b>S4 hook (first payment):</b> in the same write transaction, a CONFIRMED {@code pay} whose reference parses to
 * this tenant and a PENDING 'first' charge attempt: SUCCESS with the attempt's exact amount and currency → ONE
 * {@link BillingActivationJob} enqueued after commit (the activation itself reads the session back from Kashier and
 * re-checks everything); not SUCCESS → the attempt's {@code last_failure_code} is recorded (the hosted page allows more
 * tries, so a declined try never ends the attempt here). Nothing else is touched; no attempt → nothing.
 */
@Component
public class KashierWebhookVerifier {

    private static final Logger log = LoggerFactory.getLogger(KashierWebhookVerifier.class);

    private static final Set<String> PAID = Set.of("CAPTURED", "REFUNDED", "PARTIALLY_REFUNDED");
    private static final Set<String> REFUNDED = Set.of("REFUNDED", "PARTIALLY_REFUNDED");

    private static final ObjectMapper JSON = new ObjectMapper();

    public enum Result { CONFIRMED, MISMATCH, NOT_FOUND, AMBIGUOUS }

    record Row(UUID id, UUID tenantId, String verifyResult, String status, String transactionId,
               String merchantOrderId, String kashierOrderId, Long amountMinor, String currency, String responseCode) {}

    record Comparison(Result result, String operation, List<String> fields) {}

    private final KashierOrderLookup kashier;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final JobScheduler jobs;
    private final BillingRenewalAlerter alerter;

    /** S6a: what Kashier may send that Traced knows how to read. Anything else (a chargeback, a void…) alerts ops. */
    static final Set<String> KNOWN_OPERATIONS = Set.of("pay", "refund");

    public KashierWebhookVerifier(KashierOrderLookup kashier, JdbcTemplate jdbc, PlatformTransactionManager txm,
                                  JobScheduler jobs, BillingRenewalAlerter alerter) {
        this.kashier = kashier;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txm);
        this.jobs = jobs;
        this.alerter = alerter;
    }

    /** Verifies one stored webhook. Returns null when there is nothing to do (gone, or no longer 'pending'). */
    public Result verify(UUID eventId, UUID tenantId) {
        Row row = TenantContext.runAs(tenantId, () -> tx.execute(s -> load(eventId)));
        if (row == null || !"pending".equals(row.verifyResult())) return null;

        OrderLookup lookup = kashier.byReference(row.merchantOrderId());   // no transaction open here
        Comparison c = compare(row, lookup);

        boolean written = Boolean.TRUE.equals(TenantContext.runAs(tenantId, () -> tx.execute(s -> write(row, c))));
        if (!written) return null;
        if (c.result() == Result.CONFIRMED) {
            log.info("kashier webhook verified tenant={} event={}", tenantId, eventId);
        } else {
            log.warn("kashier webhook read-back {} tenant={} event={} fields={} — left for ops",
                    c.result().name().toLowerCase(Locale.ROOT), tenantId, eventId, c.fields());
        }
        return c.result();
    }

    private Row load(UUID eventId) {
        List<Row> rows = jdbc.query("""
                SELECT id, tenant_id, verify_result, status, transaction_id, merchant_order_id, kashier_order_id,
                       amount_minor, currency, response_code
                  FROM billing_webhook_events WHERE id = ?
                """, (rs, i) -> new Row(rs.getObject("id", UUID.class), rs.getObject("tenant_id", UUID.class),
                rs.getString("verify_result"), rs.getString("status"), rs.getString("transaction_id"),
                rs.getString("merchant_order_id"), rs.getString("kashier_order_id"),
                rs.getObject("amount_minor", Long.class), rs.getString("currency"), rs.getString("response_code")),
                eventId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    static Comparison compare(Row row, OrderLookup lookup) {
        if (lookup == null || lookup.outcome() == LookupOutcome.AMBIGUOUS) {
            return new Comparison(Result.AMBIGUOUS, null, List.of());
        }
        if (lookup.outcome() == LookupOutcome.NOT_FOUND || lookup.order() == null) {
            return new Comparison(Result.NOT_FOUND, null, List.of());
        }
        OrderInfo order = lookup.order();
        OrderTransaction t = null;
        for (OrderTransaction candidate : order.transactions()) {
            if (row.transactionId().equals(candidate.transactionId())) {
                if (t != null) return new Comparison(Result.AMBIGUOUS, null, List.of("transaction"));
                t = candidate;
            }
        }
        if (t == null) return new Comparison(Result.MISMATCH, null, List.of("transaction"));

        String operation = t.operation() == null ? null : t.operation().toLowerCase(Locale.ROOT);
        List<String> fields = new ArrayList<>();
        if (!row.status().equalsIgnoreCase(Objects.toString(t.status(), ""))) fields.add("status");

        Long kashierAmount = t.amountMinor() != null ? t.amountMinor()
                : ("pay".equals(operation) ? order.amountMinor() : null);
        if (row.amountMinor() == null || !row.amountMinor().equals(kashierAmount)) fields.add("amount");

        if (row.currency() == null || order.currency() == null || !row.currency().equalsIgnoreCase(order.currency())) {
            fields.add("currency");
        }
        if (row.kashierOrderId() != null && !row.kashierOrderId().equals(order.kashierOrderId())) {
            fields.add("kashier_order_id");
        }
        if (row.responseCode() != null && !row.responseCode().equals(t.code())) fields.add("response_code");

        String orderStatus = order.status() == null ? "" : order.status().toUpperCase(Locale.ROOT);
        boolean success = "SUCCESS".equalsIgnoreCase(row.status());
        if ("pay".equals(operation) && success != PAID.contains(orderStatus)) fields.add("order_status");
        if ("refund".equals(operation) && success && !REFUNDED.contains(orderStatus)) fields.add("order_status");

        return new Comparison(fields.isEmpty() ? Result.CONFIRMED : Result.MISMATCH, operation, List.copyOf(fields));
    }

    private boolean write(Row row, Comparison c) {
        String result = c.result().name().toLowerCase(Locale.ROOT);
        String event = c.operation() != null && c.operation().matches("[a-z_]{1,40}") ? c.operation() : null;
        int n = jdbc.update("""
                UPDATE billing_webhook_events
                   SET verify_result = ?, verified_at = now(), event = COALESCE(?, event)
                 WHERE id = ? AND verify_result = 'pending'
                """, result, event, row.id());
        if (n != 1) return false;
        ObjectNode details = JSON.createObjectNode();
        details.put("webhook_event_id", row.id().toString());
        details.put("verify_result", result);
        if (event != null) details.put("event", event);
        details.put("status", row.status());
        details.put("transaction_id", row.transactionId());
        details.put("merchant_order_id", row.merchantOrderId());
        c.fields().forEach(details.putArray("fields")::add);
        jdbc.update("""
                INSERT INTO billing_events (tenant_id, type, actor_type, details)
                VALUES (?, ?, 'system', ?::jsonb)
                """, row.tenantId(), c.result() == Result.CONFIRMED ? "webhook_verified" : "webhook_mismatch",
                details.toString());
        if (c.result() == Result.CONFIRMED && "pay".equals(event)) {
            firstPaymentHook(row);
            renewalHook(row);
            prorationHook(row);
        }
        unknownOperationAlert(row, c, event);
        return true;
    }

    /**
     * S5 — a CONFIRMED {@code pay} (SUCCESS or not) for an OPEN renewal attempt of this tenant ('pending' /
     * 'failed_ambiguous') → ONE {@link BillingRenewalSettleJob} after commit. The settle reads Kashier's order by the
     * exact reference and goes through the same guarded writes as the charge's own response and the reconciler —
     * whichever comes first wins, the others change nothing. Nothing is written here.
     */
    private void renewalHook(Row row) {
        MerchantOrderIds.Ref ref = MerchantOrderIds.parse(row.merchantOrderId()).orElse(null);
        if (ref == null || !ref.tenantId().equals(row.tenantId())) return;
        Integer open = jdbc.queryForObject("""
                SELECT count(*) FROM billing_charge_attempts
                 WHERE id = ? AND tenant_id = ? AND kind = 'renewal' AND status IN ('pending', 'failed_ambiguous')
                """, Integer.class, ref.attemptId(), row.tenantId());
        if (open == null || open == 0) return;
        UUID tenantId = row.tenantId();
        UUID attemptId = ref.attemptId();
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                BillingRenewalSettleJob.enqueue(jobs, tenantId, attemptId, "webhook");
            }
        });
    }

    /**
     * S7a — a CONFIRMED {@code pay} for an OPEN upgrade (proration) attempt of this tenant → ONE
     * {@link com.traceability.billing.plan.BillingProrationSettleJob} after commit (lookup only; the same guarded writes
     * as the charge's own response and the reconciler). Nothing is written here.
     */
    private void prorationHook(Row row) {
        MerchantOrderIds.Ref ref = MerchantOrderIds.parse(row.merchantOrderId()).orElse(null);
        if (ref == null || !ref.tenantId().equals(row.tenantId())) return;
        Integer open = jdbc.queryForObject("""
                SELECT count(*) FROM billing_charge_attempts
                 WHERE id = ? AND tenant_id = ? AND kind = 'proration' AND status IN ('pending', 'failed_ambiguous')
                """, Integer.class, ref.attemptId(), row.tenantId());
        if (open == null || open == 0) return;
        UUID tenantId = row.tenantId();
        UUID attemptId = ref.attemptId();
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                com.traceability.billing.plan.BillingProrationSettleJob.enqueue(jobs, tenantId, attemptId, "webhook");
            }
        });
    }

    /**
     * S6a — passive chargeback watch: Kashier's own transaction for this webhook is an operation Traced doesn't handle
     * (a chargeback, a dispute, a void — anything but pay / refund), or none could be named. Nothing changes: a WARN
     * (field names only) and, after commit, an operator email — ops records a chargeback by hand
     * ({@code POST /api/v1/ops/billing/attempts/{id}/chargeback}).
     */
    private void unknownOperationAlert(Row row, Comparison c, String event) {
        if (event != null && KNOWN_OPERATIONS.contains(event)) return;
        if (event == null && c.result() != Result.CONFIRMED && c.result() != Result.MISMATCH) return;   // not found yet
        String op = event == null ? "unknown" : event;
        log.warn("kashier webhook with an operation Traced doesn't handle tenant={} webhook_event={} operation={} "
                + "verify_result={} — possible chargeback, ops alerted", row.tenantId(), row.id(), op, c.result());
        UUID tenantId = row.tenantId();
        UUID eventId = row.id();
        String ref = row.merchantOrderId();
        String result = c.result().name().toLowerCase(Locale.ROOT);
        Runnable send = () -> alerter.alert("Kashier sent an operation Traced doesn't handle (" + op + ")",
                "tenant " + tenantId + ", webhook event " + eventId + ", reference " + ref + ", operation " + op
                        + ", verify result " + result + ". If this is a chargeback, record it: POST "
                        + "/api/v1/ops/billing/attempts/{attemptId}/chargeback (dry run first). Nothing was changed.");
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    send.run();
                }
            });
        } else {
            send.run();
        }
    }

    /** S4 — see the class comment. Runs inside the write transaction (tenant context = row's tenant). */
    private void firstPaymentHook(Row row) {
        MerchantOrderIds.Ref ref = MerchantOrderIds.parse(row.merchantOrderId()).orElse(null);
        if (ref == null || !ref.tenantId().equals(row.tenantId())) return;
        List<java.util.Map<String, Object>> attempts = jdbc.queryForList("""
                SELECT amount_minor, currency FROM billing_charge_attempts
                 WHERE id = ? AND tenant_id = ? AND kind IN ('first', 'recovery', 'card_verify') AND status = 'pending' FOR UPDATE
                """, ref.attemptId(), row.tenantId());
        if (attempts.isEmpty()) return;
        java.util.Map<String, Object> a = attempts.get(0);
        if ("SUCCESS".equalsIgnoreCase(row.status())) {
            boolean same = row.amountMinor() != null && row.amountMinor().equals(((Number) a.get("amount_minor")).longValue())
                    && row.currency() != null && row.currency().equalsIgnoreCase((String) a.get("currency"));
            if (!same) {
                log.warn("kashier webhook pay for attempt={} tenant={} differs from the attempt fields=[amount_or_currency] "
                        + "— not activated (the sweeper re-checks it)", ref.attemptId(), row.tenantId());
                return;
            }
            UUID tenantId = row.tenantId();
            UUID attemptId = ref.attemptId();
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    BillingActivationJob.enqueue(jobs, tenantId, attemptId, "webhook");
                }
            });
        } else if (row.responseCode() != null) {
            jdbc.update("UPDATE billing_charge_attempts SET last_failure_code = ? WHERE id = ? AND status = 'pending'",
                    row.responseCode(), ref.attemptId());
        }
    }
}
