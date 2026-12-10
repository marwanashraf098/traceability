package com.traceability.billing.checkout;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.traceability.billing.BillingPeriods;
import com.traceability.billing.kashier.CustomerReferences;
import com.traceability.billing.kashier.KashierAmount;
import com.traceability.billing.kashier.KashierClient;
import com.traceability.billing.kashier.KashierException;
import com.traceability.billing.kashier.KashierProvider;
import com.traceability.billing.kashier.MerchantOrderIds;
import com.traceability.tenancy.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * "Change card" for an ACTIVE subscriber: a hosted Kashier session for a 1.00 EGP card check (kind 'card_verify'),
 * save card forced — the same session shape as the first payment. Nothing here saves a card: only
 * {@link BillingActivationService} does (its third branch), after Kashier confirms server-side. Plan, anchor and period
 * are never touched.
 *
 * <ol>
 *   <li>An open card check whose session ran out is settled first (Kashier read, no transaction open).</li>
 *   <li>Transaction 1 (the tenant's {@code :billing-checkout} advisory lock, the subscription FOR UPDATE): active in the
 *       running mode (past_due → recovery's job; trialing / free / none → no card to change); an open card check whose
 *       session is still good is reused; any other attempt in flight (first / renewal / proration / recovery /
 *       card_verify) refuses; at most {@code daily-cap} new card checks per Cairo day; the attempt ('pending', its own
 *       {@link MerchantOrderIds} reference) + ledger {@code card_update_started}.</li>
 *   <li>No transaction: Kashier creates the session (30 minutes).</li>
 *   <li>Transaction 2: the session is stored. Kashier refused / didn't answer → the attempt 'failed' + ledger
 *       {@code card_update_failed}.</li>
 * </ol>
 */
@Service
public class BillingCardUpdateService {

    private static final Logger log = LoggerFactory.getLogger(BillingCardUpdateService.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration REUSE_MARGIN = Duration.ofMinutes(2);
    static final String DESCRIPTION = "Traced card check";

    private final KashierProvider provider;
    private final BillingKashier kashier;
    private final BillingActivationService activation;
    private final BillingCardUpdateSettings settings;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Duration sessionLength;

    public BillingCardUpdateService(KashierProvider provider, BillingKashier kashier, BillingActivationService activation,
                                    BillingCardUpdateSettings settings, JdbcTemplate jdbc, PlatformTransactionManager txm,
                                    @Value("${traced.billing.checkout.session-minutes:30}") long sessionMinutes) {
        this.provider = provider;
        this.kashier = kashier;
        this.activation = activation;
        this.settings = settings;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txm);
        this.sessionLength = Duration.ofMinutes(sessionMinutes);
    }

    public BillingCheckoutService.CheckoutResult start(UUID userId) {
        // No-save-card fallback: a card check exists only to save a card — refused while Kashier can't save one.
        if (provider.available() && !provider.config().saveCardEnabled()) {
            throw new BillingException(BillingException.Code.CARD_UPDATE_UNAVAILABLE);
        }
        UUID tenantId = TenantContext.require();
        String mode = provider.config().mode().name().toLowerCase(Locale.ROOT);

        UUID stale = tx.execute(s -> jdbc.queryForList("""
                SELECT id FROM billing_charge_attempts
                 WHERE tenant_id = ? AND kind = 'card_verify' AND status = 'pending'
                   AND session_expires_at IS NOT NULL AND session_expires_at < now()
                """, UUID.class, tenantId).stream().findFirst().orElse(null));
        if (stale != null) {
            try {
                activation.settle(tenantId, stale, "card_update");
            } catch (KashierException e) {
                log.info("billing card update: settling the expired attempt failed ({}) — refusing", e.getMessage());
            }
        }

        Object first = tx.execute(s -> {
            jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", tenantId + ":billing-checkout");
            List<Map<String, Object>> subs = jdbc.queryForList(
                    "SELECT id, state, mode FROM billing_subscriptions WHERE tenant_id = ? FOR UPDATE", tenantId);
            String state = subs.isEmpty() ? null : (String) subs.get(0).get("state");
            if ("past_due".equals(state)) throw new BillingException(BillingException.Code.CARD_UPDATE_PAST_DUE);
            if (!"active".equals(state)) throw new BillingException(BillingException.Code.CARD_UPDATE_NOT_ACTIVE);
            Map<String, Object> sub = subs.get(0);
            if (!mode.equals(sub.get("mode"))) throw new BillingException(BillingException.Code.CARD_UPDATE_UNAVAILABLE);

            List<Map<String, Object>> open = jdbc.queryForList("""
                    SELECT id, kind, status, session_url, session_expires_at FROM billing_charge_attempts
                     WHERE tenant_id = ? AND status IN ('pending', 'failed_ambiguous', 'needs_review')
                     ORDER BY created_at DESC, id DESC
                    """, tenantId);
            if (!open.isEmpty()) {
                Map<String, Object> o = open.get(0);
                OffsetDateTime exp = o.get("session_expires_at") == null ? null : odt(o.get("session_expires_at"));
                boolean usable = open.size() == 1 && "card_verify".equals(o.get("kind")) && "pending".equals(o.get("status"))
                        && o.get("session_url") != null && exp != null
                        && exp.toInstant().isAfter(Instant.now().plus(REUSE_MARGIN));
                if (usable) {
                    return new BillingCheckoutService.CheckoutResult((UUID) o.get("id"), (String) o.get("session_url"), true);
                }
                throw new BillingException(BillingException.Code.PAYMENT_IN_PROGRESS);
            }
            Long today = jdbc.queryForObject("""
                    SELECT count(*) FROM billing_charge_attempts
                     WHERE tenant_id = ? AND kind = 'card_verify' AND created_at >= ?
                    """, Long.class, tenantId, cairoMidnight());
            if (today != null && today >= settings.dailyCap()) throw new BillingException(BillingException.Code.CARD_UPDATE_LIMIT);

            jdbc.update("INSERT INTO billing_customers (tenant_id, mode, customer_reference) VALUES (?, ?, ?) "
                    + "ON CONFLICT (tenant_id, mode) DO NOTHING", tenantId, mode, CustomerReferences.forTenant(tenantId));
            UUID attemptId = UUID.randomUUID();
            String ref = MerchantOrderIds.generate(tenantId, attemptId);
            try {
                jdbc.update("""
                        INSERT INTO billing_charge_attempts
                            (id, tenant_id, kind, merchant_order_id, amount_minor, currency, mode, status, send_started_at,
                             created_by)
                        VALUES (?, ?, 'card_verify', ?, ?, 'EGP', ?, 'pending', now(), ?)
                        """, attemptId, tenantId, ref, BillingCardUpdateSettings.AMOUNT_MINOR, mode, userId);
            } catch (org.springframework.dao.DuplicateKeyException e) {
                throw new BillingException(BillingException.Code.PAYMENT_IN_PROGRESS);
            }
            ObjectNode d = JSON.createObjectNode();
            d.put("attempt_id", attemptId.toString());
            d.put("merchant_order_id", ref);
            d.put("amount_minor", BillingCardUpdateSettings.AMOUNT_MINOR);
            d.put("mode", mode);
            jdbc.update("INSERT INTO billing_events (tenant_id, subscription_id, type, actor_type, actor_id, details) "
                    + "VALUES (?, ?, 'card_update_started', 'user', ?, ?::jsonb)", tenantId, sub.get("id"), userId,
                    d.toString());
            return new Object[]{attemptId, ref};
        });
        if (first instanceof BillingCheckoutService.CheckoutResult reused) return reused;

        Object[] created = (Object[]) first;
        UUID attemptId = (UUID) created[0];
        String ref = (String) created[1];
        String customerRef = tx.execute(s -> jdbc.queryForObject(
                "SELECT customer_reference FROM billing_customers WHERE tenant_id = ? AND mode = ?", String.class,
                tenantId, mode));
        KashierClient.Session session;
        Instant expireAt = Instant.now().plus(sessionLength);
        try {
            session = kashier.createSession(new KashierClient.SessionRequest(   // no transaction open here
                    KashierAmount.ofMinor(BillingCardUpdateSettings.AMOUNT_MINOR, provider.config().maxAmountMinor()),
                    ref, customerRef, null, expireAt, DESCRIPTION));
        } catch (KashierException | IllegalArgumentException e) {
            tx.executeWithoutResult(s -> {
                int n = jdbc.update("""
                        UPDATE billing_charge_attempts
                           SET status = 'failed', response_code = 'session_not_created', settled_at = now(),
                               settled_by = 'system'
                         WHERE id = ? AND status = 'pending'
                        """, attemptId);
                if (n == 1) {
                    ObjectNode d = JSON.createObjectNode();
                    d.put("attempt_id", attemptId.toString());
                    d.put("outcome", "failed");
                    d.put("code", "session_not_created");
                    BillingCheckoutService.putKashierRefusal(d, e);
                    jdbc.update("INSERT INTO billing_events (tenant_id, type, actor_type, details) "
                            + "VALUES (?, 'card_update_failed', 'system', ?::jsonb)", tenantId, d.toString());
                }
            });
            log.warn("billing card update: Kashier session not created tenant={} attempt={} ({})", tenantId, attemptId,
                    e instanceof KashierException ke ? ke.getMessage() : "invalid request");
            throw new BillingException(BillingException.Code.PAYMENT_PAGE_UNAVAILABLE);
        }
        String url = session.sessionUrl().toString();
        tx.executeWithoutResult(s -> jdbc.update("""
                UPDATE billing_charge_attempts
                   SET kashier_session_id = ?, session_url = ?, session_expires_at = ?
                 WHERE id = ? AND status = 'pending' AND kashier_session_id IS NULL
                """, session.sessionId(), url, OffsetDateTime.ofInstant(expireAt, ZoneOffset.UTC), attemptId));
        log.info("billing card update session started tenant={} attempt={} mode={}", tenantId, attemptId, mode);
        return new BillingCheckoutService.CheckoutResult(attemptId, url, false);
    }

    /**
     * GET /billing's {@code card} (in the caller's transaction): the active card of the subscription's mode (else the
     * running mode) — brand, last 4, expiry and {@code expiringSoon} (the card's last valid day, Cairo, is before the
     * next renewal; same rule as BillingCardExpiryJob). Null when there is no active card.
     */
    Map<String, Object> card(UUID tenantId) {
        List<Map<String, Object>> subs = jdbc.queryForList(
                "SELECT state, mode, current_period_end FROM billing_subscriptions WHERE tenant_id = ?", tenantId);
        String mode = !subs.isEmpty() && subs.get(0).get("mode") != null ? (String) subs.get(0).get("mode")
                : provider.available() ? provider.config().mode().name().toLowerCase(Locale.ROOT) : null;
        if (mode == null) return null;
        List<Map<String, Object>> cards = jdbc.queryForList("""
                SELECT brand, last4, exp_month, exp_year FROM billing_payment_methods
                 WHERE tenant_id = ? AND mode = ? AND status = 'active'
                """, tenantId, mode);
        if (cards.isEmpty()) return null;
        Map<String, Object> c = cards.get(0);
        Map<String, Object> out = new LinkedHashMap<>();
        if (c.get("brand") != null) out.put("brand", c.get("brand"));
        if (c.get("last4") != null) out.put("last4", c.get("last4"));
        boolean soon = false;
        if (c.get("exp_month") != null && c.get("exp_year") != null) {
            int month = ((Number) c.get("exp_month")).intValue();
            int year = ((Number) c.get("exp_year")).intValue();
            out.put("expMonth", month);
            out.put("expYear", year);
            Object end = subs.isEmpty() ? null : subs.get(0).get("current_period_end");
            if (end != null && "active".equals(subs.get(0).get("state"))) {
                Instant cardEnd = YearMonth.of(year, month).plusMonths(1).atDay(1).atStartOfDay(BillingPeriods.CAIRO).toInstant();
                soon = !cardEnd.isAfter(odt(end).toInstant());
            }
        }
        out.put("expiringSoon", soon);
        return out;
    }

    /** GET /billing's {@code cardUpdate}: can the owner start a card change right now? */
    Map<String, Object> cardUpdate(UUID tenantId) {
        Map<String, Object> out = new LinkedHashMap<>();
        String state = jdbc.queryForList("SELECT state FROM billing_subscriptions WHERE tenant_id = ?", String.class,
                tenantId).stream().findFirst().orElse(null);
        Long inFlight = jdbc.queryForObject("""
                SELECT count(*) FROM billing_charge_attempts
                 WHERE tenant_id = ? AND status IN ('pending', 'failed_ambiguous', 'needs_review')
                """, Long.class, tenantId);
        out.put("available", "active".equals(state));
        out.put("processing", inFlight != null && inFlight > 0);
        out.put("amountMinor", BillingCardUpdateSettings.AMOUNT_MINOR);
        return out;
    }

    public BillingCardUpdateSettings settings() {
        return settings;
    }

    private static OffsetDateTime cairoMidnight() {
        return Instant.now().atZone(BillingPeriods.CAIRO).toLocalDate().atStartOfDay(BillingPeriods.CAIRO).toOffsetDateTime();
    }

    private static OffsetDateTime odt(Object v) {
        if (v instanceof OffsetDateTime o) return o;
        if (v instanceof java.sql.Timestamp t) return t.toInstant().atOffset(ZoneOffset.UTC);
        throw new IllegalStateException("unexpected timestamp type");
    }
}
