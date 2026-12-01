package com.traceability.billing.checkout;

import com.traceability.billing.kashier.KashierClient;

/**
 * Kashier S4 — the three Kashier calls the first payment makes, as a seam so tests can stub Kashier (production:
 * {@link BillingCheckoutBeans}, the provider's one client). Every call is one HTTP attempt and must run with NO DB
 * transaction open (KashierClient refuses otherwise). Throws {@link com.traceability.billing.kashier.KashierException}.
 */
public interface BillingKashier {

    KashierClient.Session createSession(KashierClient.SessionRequest request);

    KashierClient.SessionPayment sessionPayment(String sessionId);

    KashierClient.OrderLookup orderByReference(String merchantOrderId);
}
