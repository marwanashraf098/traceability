package com.traceability.billing.checkout;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * "Change card" for an active subscriber — switches.
 * <ul>
 *   <li>{@code TRACED_BILLING_CARD_UPDATE_ENABLED} (false) — off: {@code POST /billing/card} answers 404 and GET
 *       /billing carries no {@code card} / {@code cardUpdate} keys. Billing must also be on for the tenant
 *       (BillingRollout, through BillingEndpointsOffFilter).</li>
 *   <li>{@code traced.billing.card-update.daily-cap} (3) — new card-check sessions an owner may start per Cairo day.</li>
 * </ul>
 * The card check always costs {@link #AMOUNT_MINOR} (1.00 EGP — the amount Kashier spike E6 proved saves a card that
 * renews by CONTAUTH); it is kept, never refunded, and gets a 'card_check' receipt.
 */
@Component
public class BillingCardUpdateSettings {

    /** 1.00 EGP in piastres. */
    public static final long AMOUNT_MINOR = 100;

    private volatile boolean enabled;
    private final int dailyCap;

    public BillingCardUpdateSettings(@Value("${traced.billing.card-update.enabled:false}") boolean enabled,
                                     @Value("${traced.billing.card-update.daily-cap:3}") int dailyCap) {
        if (dailyCap < 1) throw new IllegalArgumentException("traced.billing.card-update.daily-cap must be >= 1");
        this.enabled = enabled;
        this.dailyCap = dailyCap;
    }

    public boolean enabled() {
        return enabled;
    }

    public int dailyCap() {
        return dailyCap;
    }

    /** Tests only. */
    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }
}
