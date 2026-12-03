package com.traceability.billing.checkout;

import com.traceability.billing.kashier.KashierClient;
import com.traceability.billing.kashier.KashierProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Kashier S4 — production wiring of {@link BillingKashier}. */
@Configuration
public class BillingCheckoutBeans {

    @Bean
    public BillingKashier billingKashier(KashierProvider kashier) {
        return new BillingKashier() {
            @Override
            public KashierClient.Session createSession(KashierClient.SessionRequest request) {
                return kashier.client().createSession(request);
            }

            @Override
            public KashierClient.SessionPayment sessionPayment(String sessionId) {
                return kashier.client().getSessionPayment(sessionId);
            }

            @Override
            public KashierClient.OrderLookup orderByReference(String merchantOrderId) {
                return kashier.client().getOrderByReference(merchantOrderId);
            }

            @Override
            public KashierClient.DeleteResult deleteToken(String cardToken, String customerReference) {
                return kashier.client().deleteToken(cardToken, customerReference);
            }
        };
    }
}
