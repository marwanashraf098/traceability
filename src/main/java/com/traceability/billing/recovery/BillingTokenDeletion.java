package com.traceability.billing.recovery;

import com.traceability.billing.BillingCardCipher;
import com.traceability.billing.checkout.BillingKashier;
import com.traceability.billing.kashier.KashierClient;
import com.traceability.billing.kashier.KashierProvider;
import com.traceability.billing.renewal.BillingRenewalAlerter;
import com.traceability.tenancy.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Kashier S6a — deletes the OLD card's token at Kashier after "Use another card" replaced it (the old payment method
 * was soft-deleted with {@code kashier_delete_requested_at} in the recovery's own transaction). One Kashier call per
 * try, with NO transaction open; the outcome is recorded on the payment method. A failure never blocks anything: the
 * first failure alerts ops, {@link BillingRecoverySweepJob} tries again, and the last allowed try alerts again.
 * The token lives only in this method's memory — never logged, never a job argument.
 */
@Component
public class BillingTokenDeletion {

    private static final Logger log = LoggerFactory.getLogger(BillingTokenDeletion.class);

    /** HELD: an open attempt still names this card — not deleted yet, no try spent; the sweep asks again. */
    public enum Outcome { DELETED, FAILED, NOTHING, HELD }

    /**
     * A charge attempt that is still open (claimed, sending, unconfirmed or in review) and names the card: a renewal
     * claimed on it may still send with its token, and ops may still settle it — the token must stay until it closes.
     * (Change card, 2026-12-06; also covers "Use another card".)
     */
    static final String STILL_NAMED_SQL = """
            SELECT EXISTS (SELECT 1 FROM billing_charge_attempts
                            WHERE tenant_id = ? AND payment_method_id = ?
                              AND status IN ('pending', 'failed_ambiguous', 'needs_review'))
            """;

    private final BillingKashier kashier;
    private final KashierProvider provider;
    private final BillingCardCipher cipher;
    private final BillingRenewalAlerter alerter;
    private final BillingRecoverySettings settings;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    public BillingTokenDeletion(BillingKashier kashier, KashierProvider provider, BillingCardCipher cipher,
                                BillingRenewalAlerter alerter, BillingRecoverySettings settings, JdbcTemplate jdbc,
                                PlatformTransactionManager txm) {
        this.kashier = kashier;
        this.provider = provider;
        this.cipher = cipher;
        this.alerter = alerter;
        this.settings = settings;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txm);
    }

    public Outcome delete(UUID tenantId, UUID paymentMethodId) {
        if (!provider.available()) return Outcome.NOTHING;
        String running = provider.config().mode().name().toLowerCase(java.util.Locale.ROOT);
        boolean[] held = new boolean[1];
        Map<String, Object> pm = TenantContext.runAs(tenantId, () -> tx.execute(s -> {
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    SELECT m.mode, m.card_token_encrypted, m.kashier_delete_attempts, c.customer_reference
                      FROM billing_payment_methods m
                      LEFT JOIN billing_customers c ON c.tenant_id = m.tenant_id AND c.mode = m.mode
                     WHERE m.id = ? AND m.tenant_id = ? AND m.status = 'deleted'
                       AND m.kashier_delete_requested_at IS NOT NULL AND m.kashier_token_deleted_at IS NULL
                       AND m.kashier_delete_attempts < ?
                    """, paymentMethodId, tenantId, settings.tokenDeleteMaxAttempts());
            if (rows.isEmpty()) return null;
            held[0] = Boolean.TRUE.equals(jdbc.queryForObject(STILL_NAMED_SQL, Boolean.class, tenantId, paymentMethodId));
            return rows.get(0);
        }));
        if (pm == null || !running.equals(pm.get("mode"))) return Outcome.NOTHING;
        if (held[0]) {
            log.info("billing old card token delete held tenant={} payment_method={} — an open charge attempt still names "
                    + "it; the sweep asks again", tenantId, paymentMethodId);
            return Outcome.HELD;
        }

        String error;
        try {
            String customer = (String) pm.get("customer_reference");
            if (customer == null) throw new IllegalStateException("no customer reference");
            String token = cipher.decryptCardToken(tenantId, paymentMethodId, (String) pm.get("mode"),
                    (String) pm.get("card_token_encrypted"));
            KashierClient.DeleteResult r = kashier.deleteToken(token, customer);   // ONE call, no transaction open
            if (r != null && r.outcome() == KashierClient.DeleteOutcome.DELETED) {
                TenantContext.runAs(tenantId, () -> tx.execute(s -> jdbc.update("""
                        UPDATE billing_payment_methods
                           SET kashier_token_deleted_at = now(), kashier_delete_attempts = kashier_delete_attempts + 1,
                               kashier_delete_error = NULL
                         WHERE id = ? AND tenant_id = ? AND kashier_token_deleted_at IS NULL
                        """, paymentMethodId, tenantId)));
                log.info("billing old card token deleted at Kashier tenant={} payment_method={}", tenantId, paymentMethodId);
                return Outcome.DELETED;
            }
            error = r == null ? "no_result" : (r.outcome().name().toLowerCase(java.util.Locale.ROOT)
                    + (r.httpStatus() > 0 ? ":" + r.httpStatus() : "") + (r.code() == null ? "" : ":" + r.code()));
        } catch (RuntimeException e) {
            error = e.getClass().getSimpleName();
        }
        String stored = error.replaceAll("[^A-Za-z0-9_.:-]", "_");
        String code = stored.length() > 100 ? stored.substring(0, 100) : stored;
        Integer attempts = TenantContext.runAs(tenantId, () -> tx.execute(s -> jdbc.queryForObject("""
                UPDATE billing_payment_methods
                   SET kashier_delete_attempts = kashier_delete_attempts + 1, kashier_delete_error = ?
                 WHERE id = ? AND tenant_id = ?
                RETURNING kashier_delete_attempts
                """, Integer.class, code, paymentMethodId, tenantId)));
        int n = attempts == null ? 0 : attempts;
        log.warn("billing old card token NOT deleted at Kashier tenant={} payment_method={} attempt={} error={}",
                tenantId, paymentMethodId, n, code);
        if (n == 1 || n >= settings.tokenDeleteMaxAttempts()) {
            alerter.alert(n >= settings.tokenDeleteMaxAttempts() ? "Old card token still not deleted at Kashier"
                            : "Old card token not deleted at Kashier",
                    "tenant " + tenantId + ", payment method " + paymentMethodId + ": deleting the replaced card's token "
                            + "at Kashier failed (" + code + ", try " + n + " of " + settings.tokenDeleteMaxAttempts()
                            + "). The new card is active and the payment is recorded — nothing is blocked. "
                            + (n >= settings.tokenDeleteMaxAttempts() ? "No more automatic tries: delete it by hand."
                                    : "Traced will try again."));
        }
        return Outcome.FAILED;
    }
}
