package com.traceability.billing.webhook;

import com.traceability.billing.kashier.KashierClient;

/**
 * Kashier S3 — the one Kashier read the webhook read-back makes: {@link KashierClient#getOrderByReference} (exact
 * {@code merchantOrderId} match). A seam so tests can stub Kashier; production is {@link KashierWebhookBeans}.
 * Throws {@link com.traceability.billing.kashier.KashierException} when Kashier couldn't be asked.
 */
@FunctionalInterface
public interface KashierOrderLookup {
    KashierClient.OrderLookup byReference(String merchantOrderId);
}
