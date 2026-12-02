package com.traceability.billing.renewal;

import com.traceability.billing.kashier.KashierAmount;
import com.traceability.billing.kashier.KashierClient;

/**
 * Kashier S5 — the Kashier calls the renewal engine makes, as a seam so tests can stub Kashier (production:
 * {@link BillingRenewalBeans}, the provider's one {@link KashierClient}, whose every response body goes through
 * {@code KashierSanitizer} before it is logged). Every call is ONE HTTP attempt and must run with NO DB transaction open
 * (KashierClient refuses otherwise).
 */
public interface BillingRenewalKashier {

    /** {@code payWithToken} — CONTAUTH on the saved card. Never re-sent by any caller. */
    KashierClient.PaymentResult pay(String merchantOrderId, KashierAmount amount, KashierClient.CardCredentials card,
                                    String customerReference);

    /** Exact-reference order lookup (read only). Throws {@code KashierException} on an HTTP failure. */
    KashierClient.OrderLookup orderByReference(String merchantOrderId);
}
