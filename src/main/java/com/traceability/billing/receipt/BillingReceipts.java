package com.traceability.billing.receipt;

import com.traceability.billing.renewal.BillingRenewalAlerter;
import com.traceability.tenancy.TenantContext;
import org.jobrunr.scheduling.JobScheduler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Kashier S5b — THE receipt issuer: the ONLY writer of {@code billing_receipts} rows and of
 * {@code billing_receipt_counters}. One receipt per succeeded first / renewal attempt (UNIQUE attempt_id).
 *
 * <p><b>Inside the settle</b> ({@link #issueWithinSettle}) — called by the two "succeeded" writers,
 * {@code BillingActivationService.activate} and {@code BillingRenewalService.succeeded}, right after the attempt is
 * marked succeeded, so every settle source (Kashier's response, the webhook, the reconciler, ops resolve, the
 * first-payment sweep) gets it. It runs under a SAVEPOINT: the number is taken from the counter in the SAME transaction
 * (gap-free — a rolled-back settle gives the number back), and if ANYTHING in issuing fails the work is rolled back to
 * the savepoint, logged (WARN, class only) and operators are alerted after commit — the settle itself still commits. A
 * receipt problem never stops a real payment being recorded. After commit the email job is enqueued.
 *
 * <p><b>Late</b> ({@link #issueLate}) — the sweep's "missing receipt" check, for a succeeded attempt the settle could
 * not give one (its number may then be out of payment order — accepted).
 */
@Component
public class BillingReceipts {

    private static final Logger log = LoggerFactory.getLogger(BillingReceipts.class);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final JobScheduler jobs;
    private final BillingRenewalAlerter alerter;

    public BillingReceipts(JdbcTemplate jdbc, PlatformTransactionManager txm, JobScheduler jobs,
                           BillingRenewalAlerter alerter) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txm);
        this.jobs = jobs;
        this.alerter = alerter;
    }

    /**
     * Inside the settle transaction (the attempt is already 'succeeded' and locked by it). Returns the receipt id, or
     * null when none was issued (already there, or issuing failed — rolled back to the savepoint, the settle goes on).
     * Never throws.
     */
    public UUID issueWithinSettle(TransactionStatus status, UUID tenantId, UUID attemptId) {
        Object savepoint;
        try {
            savepoint = status.createSavepoint();
        } catch (RuntimeException e) {
            failed(tenantId, attemptId, e);
            return null;
        }
        try {
            Issued issued = issue(tenantId, attemptId);
            status.releaseSavepoint(savepoint);
            if (issued != null && issued.created()) afterCommit(() -> enqueueSend(tenantId, issued.id()));
            return issued == null ? null : issued.id();
        } catch (RuntimeException e) {
            try {
                status.rollbackToSavepoint(savepoint);
            } catch (RuntimeException rollback) {
                // The savepoint could not be restored: the settle transaction is no longer usable — let it fail as it
                // would have without receipts (nothing is committed, the settle is re-tried by its own paths).
                log.error("billing receipt: rollback to savepoint failed tenant={} attempt={} error={}", tenantId,
                        attemptId, rollback.getClass().getSimpleName());
                throw rollback;
            }
            failed(tenantId, attemptId, e);
            return null;
        }
    }

    /** The sweep: issue a receipt for a succeeded attempt that has none, in its own transaction. Never throws. */
    public UUID issueLate(UUID tenantId, UUID attemptId) {
        try {
            Issued issued = TenantContext.runAs(tenantId, () -> tx.execute(s -> issue(tenantId, attemptId)));
            if (issued == null || !issued.created()) return null;
            log.info("billing receipt issued late tenant={} attempt={} receipt={}", tenantId, attemptId, issued.id());
            enqueueSend(tenantId, issued.id());
            return issued.id();
        } catch (RuntimeException e) {
            log.warn("billing receipt: late issue failed tenant={} attempt={} error={}", tenantId, attemptId,
                    e.getClass().getSimpleName());
            return null;
        }
    }

    record Issued(UUID id, boolean created) {}

    private record Source(String kind, String mode, long amountMinor, String currency, String transactionId,
                          String merchantOrderId, OffsetDateTime paidAt, String planCode, String interval,
                          OffsetDateTime periodStart, OffsetDateTime periodEnd, String brand, String last4,
                          String billedTo) {}

    /** In a transaction with the tenant's context. Locks the attempt; at most one receipt per attempt. */
    private Issued issue(UUID tenantId, UUID attemptId) {
        List<Source> rows = jdbc.query("""
                SELECT a.kind, a.mode, a.amount_minor, a.currency, a.transaction_id, a.merchant_order_id,
                       COALESCE(a.settled_at, now()) AS paid_at, COALESCE(p.plan_code, a.plan_code) AS plan_code,
                       COALESCE(p.interval, a.interval) AS interval,
                       COALESCE(p.period_start, a.covers_from) AS period_start,
                       COALESCE(p.period_end, a.covers_to) AS period_end,
                       pm.brand, pm.last4, t.name AS billed_to
                  FROM billing_charge_attempts a
                  JOIN tenants t ON t.id = a.tenant_id
                  LEFT JOIN billing_periods p ON p.id = a.period_id AND p.tenant_id = a.tenant_id
                  LEFT JOIN LATERAL (""" + CARD_SQL + """
                       ) pm ON true
                 WHERE a.id = ? AND a.tenant_id = ? AND a.status = 'succeeded'
                   AND a.kind IN ('first', 'renewal', 'recovery', 'proration', 'card_verify')
                   FOR UPDATE OF a
                """, (rs, i) -> new Source(rs.getString("kind"), rs.getString("mode"), rs.getLong("amount_minor"),
                        rs.getString("currency"), rs.getString("transaction_id"), rs.getString("merchant_order_id"),
                        rs.getObject("paid_at", OffsetDateTime.class), rs.getString("plan_code"),
                        rs.getString("interval"), rs.getObject("period_start", OffsetDateTime.class),
                        rs.getObject("period_end", OffsetDateTime.class), rs.getString("brand"), rs.getString("last4"),
                        rs.getString("billed_to")), attemptId, tenantId);
        if (rows.isEmpty()) return null;
        List<UUID> existing = jdbc.queryForList("SELECT id FROM billing_receipts WHERE attempt_id = ?", UUID.class,
                attemptId);
        if (!existing.isEmpty()) return new Issued(existing.get(0), false);

        Source a = rows.get(0);
        int year = ReceiptFormat.cairoDate(a.paidAt()).getYear();
        String series = a.mode() + "-" + year;
        long seq = jdbc.queryForObject("""
                INSERT INTO billing_receipt_counters (series, last_number) VALUES (?, 1)
                ON CONFLICT (series) DO UPDATE SET last_number = billing_receipt_counters.last_number + 1
                RETURNING last_number
                """, Long.class, series);
        String number = number(a.mode(), year, seq);
        String reference = a.transactionId() != null ? a.transactionId() : a.merchantOrderId();
        UUID id = jdbc.queryForObject("""
                INSERT INTO billing_receipts
                    (tenant_id, attempt_id, mode, series, seq, receipt_number, kind, paid_at, plan_code, interval,
                     period_start, period_end, amount_minor, currency, card_brand, card_last4, payment_reference,
                     billed_to)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id
                """, UUID.class, tenantId, attemptId, a.mode(), series, seq, number,
                receiptKind(a.kind()), a.paidAt(),
                a.planCode(), a.interval(), a.periodStart(), a.periodEnd(), a.amountMinor(), a.currency(),
                a.brand(), a.last4(), reference, a.billedTo());
        // S6a (H): the ledger records the receipt — in the same savepoint, so a failed issue leaves no row either.
        jdbc.update("""
                INSERT INTO billing_events (tenant_id, type, actor_type, details)
                VALUES (?, 'receipt_issued', 'system',
                        jsonb_build_object('receipt_id', ?::text, 'receipt_number', ?::text, 'attempt_id', ?::text))
                """, tenantId, id.toString(), number, attemptId.toString());
        return new Issued(id, true);
    }

    /**
     * The receipt's kind for an attempt's kind. S6a: a recovery ("Use another card") pays a renewal period — a renewal
     * receipt. Change card: the 1.00 EGP card check — a 'card_check' receipt.
     */
    static String receiptKind(String attemptKind) {
        return switch (attemptKind) {
            case "recovery" -> "renewal";
            case "card_verify" -> "card_check";
            default -> attemptKind;
        };
    }

    /**
     * The card a charge used: a renewal names it ({@code payment_method_id}); a first payment's card is the one saved
     * from its own Kashier session. Shared with the payment history.
     */
    static final String CARD_SQL = """
            SELECT m.brand, m.last4 FROM billing_payment_methods m
             WHERE m.tenant_id = a.tenant_id
               AND (m.id = a.payment_method_id
                    OR (a.payment_method_id IS NULL AND a.kashier_session_id IS NOT NULL
                        AND m.kashier_session_id = a.kashier_session_id))
             ORDER BY (m.id = a.payment_method_id) DESC NULLS LAST, m.created_at DESC
             LIMIT 1
            """;

    /** live: TRC-2026-000001; test: TRC-TEST-2026-000001. Six digits, wider past 999,999. */
    public static String number(String mode, int year, long seq) {
        return "TRC-" + ("test".equals(mode) ? "TEST-" : "") + year + "-" + String.format("%06d", seq);
    }

    private void failed(UUID tenantId, UUID attemptId, RuntimeException e) {
        String error = e.getClass().getSimpleName();
        log.warn("billing receipt: issuing failed inside the settle — payment recorded, receipt left for the sweep "
                + "tenant={} attempt={} error={}", tenantId, attemptId, error);
        afterCommit(() -> alerter.alert("Receipt not issued",
                "tenant " + tenantId + ", attempt " + attemptId + ": the payment was recorded but its receipt could not "
                        + "be issued (" + error + "). The receipt sweep will try again."));
    }

    private void enqueueSend(UUID tenantId, UUID receiptId) {
        BillingReceiptEmailJob.enqueue(jobs, tenantId, receiptId);
    }

    /** Runs after the surrounding transaction commits; never throws into the settle's caller. */
    private static void afterCommit(Runnable r) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            safely(r);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                safely(r);
            }
        });
    }

    private static void safely(Runnable r) {
        try {
            r.run();
        } catch (RuntimeException e) {
            log.warn("billing receipt: after-commit step failed (the sweep catches up) error={}",
                    e.getClass().getSimpleName());
        }
    }
}
