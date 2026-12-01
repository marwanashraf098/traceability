package com.traceability.billing.webhook;

import com.traceability.billing.BillingRollout;
import com.traceability.billing.kashier.KashierAmount;
import com.traceability.billing.kashier.KashierProvider;
import com.traceability.billing.kashier.KashierSignatures;
import com.traceability.billing.kashier.KashierSignatures.WebhookVerification;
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

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Kashier S3 — receives one webhook delivery. RECORDS ONLY: no subscription, period or charge attempt changes.
 *
 * <ol>
 *   <li>The signature is checked FIRST ({@link KashierSignatures#verifyWebhook}), before any DB work. Invalid /
 *       missing → one log line {@code kashier webhook rejected reason=…} (never the body or a header), nothing
 *       stored. The caller still answers 200 so Kashier stops re-sending an event that can never verify
 *       (e.g. {@code session_expired}, whose signature recipe is unknown).</li>
 *   <li>Only SIGNED values are read ({@link WebhookVerification#signed}) — status, transactionId, merchantOrderId,
 *       kashierOrderId, amount, currency, transactionResponseCode. The top-level {@code event} is outside
 *       {@code data} and NOT signed, so it is never read; the read-back fills it from Kashier's own record. Card
 *       tokens / ccvToken / card data are never signed and never touched.</li>
 *   <li>The tenant comes from the reference ({@link MerchantOrderIds#parse}); an unknown shape, a tenant that isn't
 *       visible, or a tenant billing isn't on for → logged, nothing stored.</li>
 *   <li>Under {@code TenantContext.runAs(tenant)}, one short transaction: INSERT … ON CONFLICT (tenant_id,
 *       transaction_id, status) DO NOTHING. A new row → ONE read-back job (event id + tenant id only — no body, no
 *       token) enqueued after commit. A duplicate delivery → nothing more.</li>
 * </ol>
 * Never calls Kashier.
 */
@Component
public class KashierWebhookReceiver {

    private static final Logger log = LoggerFactory.getLogger(KashierWebhookReceiver.class);

    public enum Outcome { STORED, DUPLICATE, REJECTED }

    /** The only fields read from a webhook, all through {@code signed(key)}. */
    static final List<String> SIGNED_FIELDS = List.of("status", "transactionId", "merchantOrderId",
            "kashierOrderId", "amount", "currency", "transactionResponseCode");

    private static final Pattern SAFE_ID = Pattern.compile("[A-Za-z0-9_.:-]{1,128}");
    private static final Pattern SAFE_CODE = Pattern.compile("[A-Za-z0-9_.:-]{1,40}");
    private static final Pattern CURRENCY = Pattern.compile("[A-Z]{3}");

    static final String INSERT_SQL = """
            INSERT INTO billing_webhook_events
                (tenant_id, mode, status, transaction_id, merchant_order_id, kashier_order_id,
                 amount_minor, currency, response_code)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (tenant_id, transaction_id, status) DO NOTHING
            RETURNING id
            """;

    private final KashierProvider kashier;
    private final BillingRollout rollout;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final JobScheduler jobs;

    public KashierWebhookReceiver(KashierProvider kashier, BillingRollout rollout, JdbcTemplate jdbc,
                                  PlatformTransactionManager txm, JobScheduler jobs) {
        this.kashier = kashier;
        this.rollout = rollout;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txm);
        this.jobs = jobs;
    }

    /** Signed, validated values of one delivery. */
    record Delivery(String status, String transactionId, String merchantOrderId, UUID tenantId,
                    String kashierOrderId, Long amountMinor, String currency, String responseCode) {}

    public Outcome receive(byte[] body, String signatureHeader) {
        if (!kashier.available()) return rejected("billing_off");
        if (signatureHeader == null || signatureHeader.isBlank()) return rejected("missing_signature");
        WebhookVerification v = KashierSignatures.verifyWebhook(kashier.config().paymentApiKey(),
                new String(body, StandardCharsets.UTF_8), signatureHeader);
        if (!v.valid()) return rejected("invalid_signature");

        Delivery d;
        try {
            d = read(v);
        } catch (IllegalArgumentException e) {
            return rejected(e.getMessage());
        }
        if (d == null) return rejected("unknown_reference");
        return store(d);
    }

    /** Reads and validates the signed values; null = the reference isn't Traced's. Throws with a reason slug. */
    static Delivery read(WebhookVerification v) {
        String status = signedOrNull(v, "status");
        String transactionId = signedOrNull(v, "transactionId");
        String ref = signedOrNull(v, "merchantOrderId");
        if (status == null || transactionId == null || ref == null) throw new IllegalArgumentException("missing_field");
        Optional<MerchantOrderIds.Ref> parsed = MerchantOrderIds.parse(ref);
        if (parsed.isEmpty()) return null;
        status = status.trim().toUpperCase(java.util.Locale.ROOT);
        if (!SAFE_CODE.matcher(status).matches() || !SAFE_ID.matcher(transactionId).matches()) {
            throw new IllegalArgumentException("bad_field");
        }
        String kashierOrderId = signedOrNull(v, "kashierOrderId");
        if (kashierOrderId != null && !SAFE_ID.matcher(kashierOrderId).matches()) throw new IllegalArgumentException("bad_field");
        String amount = signedOrNull(v, "amount");
        Long amountMinor = null;
        if (amount != null) {
            try {
                amountMinor = KashierAmount.parseMajor(amount);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("bad_amount");
            }
        }
        String currency = signedOrNull(v, "currency");
        if (currency != null && !CURRENCY.matcher(currency).matches()) throw new IllegalArgumentException("bad_field");
        String code = signedOrNull(v, "transactionResponseCode");
        if (code != null && !SAFE_CODE.matcher(code).matches()) throw new IllegalArgumentException("bad_field");
        return new Delivery(status, transactionId, ref, parsed.get().tenantId(), kashierOrderId, amountMinor,
                currency, code);
    }

    /** A signed value, or null when Kashier didn't sign that key. Never reads an unsigned value. */
    static String signedOrNull(WebhookVerification v, String key) {
        if (!v.signedKeys().contains(key)) return null;
        String s = v.signed(key);
        return s == null || s.isBlank() ? null : s;
    }

    private Outcome store(Delivery d) {
        String mode = kashier.config().mode().name().toLowerCase(java.util.Locale.ROOT);
        Outcome o = TenantContext.runAs(d.tenantId(), () -> tx.execute(s -> {
            if (!rollout.on(d.tenantId())) return Outcome.REJECTED;
            List<UUID> ids = jdbc.queryForList(INSERT_SQL, UUID.class, d.tenantId(), mode, d.status(),
                    d.transactionId(), d.merchantOrderId(), d.kashierOrderId(), d.amountMinor(), d.currency(),
                    d.responseCode());
            if (ids.isEmpty()) return Outcome.DUPLICATE;
            UUID eventId = ids.get(0);
            UUID tenantId = d.tenantId();
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    enqueueVerify(jobs, eventId, tenantId);
                }
            });
            log.info("kashier webhook stored tenant={} event={}", tenantId, eventId);
            return Outcome.STORED;
        }));
        if (o == Outcome.REJECTED) return rejected("billing_not_on_for_tenant");
        if (o == Outcome.DUPLICATE) log.info("kashier webhook duplicate tenant={}", d.tenantId());
        return o;
    }

    static void enqueueVerify(JobScheduler jobs, UUID eventId, UUID tenantId) {
        jobs.<KashierWebhookVerifyJob>enqueue(j -> j.verify(eventId, tenantId));
    }

    private static Outcome rejected(String reason) {
        log.info("kashier webhook rejected reason={}", reason);
        return Outcome.REJECTED;
    }
}
