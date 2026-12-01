package com.traceability.billing.webhook;

import com.traceability.billing.kashier.KashierProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Kashier S3 — production wiring of the read-back's Kashier call (the provider's one client). */
@Configuration
public class KashierWebhookBeans {

    @Bean
    public KashierOrderLookup kashierOrderLookup(KashierProvider kashier) {
        return ref -> kashier.client().getOrderByReference(ref);
    }
}
