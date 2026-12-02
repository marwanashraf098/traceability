package com.traceability.billing.renewal;

import com.traceability.billing.kashier.KashierAmount;
import com.traceability.billing.kashier.KashierClient;
import com.traceability.billing.kashier.KashierProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Kashier S5 — production wiring of {@link BillingRenewalKashier}. */
@Configuration
public class BillingRenewalBeans {

    @Bean
    public BillingRenewalKashier billingRenewalKashier(KashierProvider kashier) {
        return new BillingRenewalKashier() {
            @Override
            public KashierClient.PaymentResult pay(String merchantOrderId, KashierAmount amount,
                                                   KashierClient.CardCredentials card, String customerReference) {
                return kashier.client().payWithToken(merchantOrderId, amount, card, customerReference);
            }

            @Override
            public KashierClient.OrderLookup orderByReference(String merchantOrderId) {
                return kashier.client().getOrderByReference(merchantOrderId);
            }
        };
    }
}
