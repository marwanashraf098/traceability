package com.traceability.billing.freegate;

import jakarta.annotation.PostConstruct;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Free plan gate switches (2026-12-10). {@code TRACED_BILLING_FREE_GATE_ENABLED} (default false — no gate, no 423, no
 * /me key, no job work) and {@code TRACED_BILLING_FREE_HIDE_DELAY_DAYS} (default 7 — how long after the move to Free
 * Shopify stock goes down by the held pieces). Both logged at startup.
 */
@Component
public class FreeGateSettings {

    private static final Logger log = LoggerFactory.getLogger(FreeGateSettings.class);

    private volatile boolean enabled;
    private volatile int hideDelayDays;

    public FreeGateSettings(@Value("${traced.billing.free-gate.enabled:false}") boolean enabled,
                            @Value("${traced.billing.free-gate.hide-delay-days:7}") int hideDelayDays) {
        if (hideDelayDays < 0 || hideDelayDays > 60) {
            throw new IllegalStateException("TRACED_BILLING_FREE_HIDE_DELAY_DAYS must be 0..60");
        }
        this.enabled = enabled;
        this.hideDelayDays = hideDelayDays;
    }

    @PostConstruct
    void logConfig() {
        log.info("Free plan gate: enabled={} hide delay days={}", enabled, hideDelayDays);
    }

    public boolean enabled() { return enabled; }

    public Duration hideDelay() { return Duration.ofDays(hideDelayDays); }

    /** Tests only. */
    public void setEnabled(boolean enabled) { this.enabled = enabled; }

    /** Tests only. */
    public void setHideDelayDays(int days) { this.hideDelayDays = days; }
}
