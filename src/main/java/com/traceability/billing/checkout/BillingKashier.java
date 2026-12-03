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

    /**
     * S6a — deletes a replaced card's token at Kashier (after "Use another card"). One attempt; the caller records the
     * outcome and retries later — it never blocks the recovery. Default: not available (a stub without it fails cleanly).
     */
    default KashierClient.DeleteResult deleteToken(String cardToken, String customerReference) {
        throw new UnsupportedOperationException("deleteToken not wired");
    }
}
