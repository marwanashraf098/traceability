package com.traceability.billing.kashier;

import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Kashier wiring (S3). Builds the {@link KashierConfig} and ONE {@link KashierClient} only while billing can be on
 * anywhere ({@link KashierConfigPostProcessor#billingCanBeOn}) — the same condition the startup guard checks, so a
 * store with billing off needs no Kashier keys and nothing here is built. {@link #available()} = false → every
 * Kashier path (webhook, read-back, sweeper) stays off.
 */
@Component
public class KashierProvider {

    private final KashierConfig config;
    private final KashierClient client;

    public KashierProvider(Environment env) {
        if (KashierConfigPostProcessor.billingCanBeOn(env)) {
            this.config = KashierConfig.from(env);
            this.client = new KashierClient(config);
            org.slf4j.LoggerFactory.getLogger(KashierProvider.class).info(
                    "Kashier mode={} save-card-enabled={}", config.mode().name().toLowerCase(java.util.Locale.ROOT),
                    config.saveCardEnabled());
        } else {
            this.config = null;
            this.client = null;
        }
    }

    /** Billing can be on somewhere and Kashier is configured. */
    public boolean available() {
        return config != null;
    }

    public KashierConfig config() {
        if (config == null) throw new IllegalStateException("Kashier is not configured (billing is off everywhere)");
        return config;
    }

    public KashierClient client() {
        if (client == null) throw new IllegalStateException("Kashier is not configured (billing is off everywhere)");
        return client;
    }
}
