package com.traceability.billing.entitlements;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Kashier S6b — plan-limit switches. They apply only where BillingRollout is on for the tenant (off → unlimited,
 * {@link Entitlements}). Defaults: nothing refused, nothing sent.
 * <ul>
 *   <li>{@code TRACED_ENTITLEMENTS_ENFORCED} (false) — refusals ("add" past a limit → 409, a feature not in the plan →
 *       404, hidden in /me).</li>
 *   <li>{@code TRACED_ENTITLEMENTS_DRY_RUN} (TRUE) — while on, a refusal is only logged
 *       {@code entitlement WOULD BLOCK tenant=… action=… dimension=… counted=… adding=… limit=…}; nothing is refused.</li>
 *   <li>{@code TRACED_ENTITLEMENTS_NOTICES_ENABLED} (false) — the owner's 80 % / 100 % banner and emails.</li>
 *   <li>{@code TRACED_PLAN_FEATURES_ENFORCED} (TRUE, 2026-12-10) — plan FEATURES (Analytics / Finances, Bazar POS) are
 *       refused on a plan without them (403 PLAN_FEATURE_LOCKED, /me planFeatures) independently of the two limit
 *       switches above — live bug 2026-12-10: Free stores saw Finances because features followed {@link #refusing()}.
 *       False = the kill switch (only a WOULD BLOCK line).</li>
 * </ul>
 * Refusing a LIMIT needs enforced AND NOT dry run ({@link #refusing()}); refusing a FEATURE needs
 * {@link #featuresRefusing()} only.
 */
@Component
public class EntitlementSettings {

    private volatile boolean enforced;
    private volatile boolean dryRun;
    private volatile boolean noticesEnabled;
    private volatile boolean featuresEnforced;

    public EntitlementSettings(@Value("${traced.entitlements.enforced:false}") boolean enforced,
                               @Value("${traced.entitlements.dry-run:true}") boolean dryRun,
                               @Value("${traced.entitlements.notices-enabled:false}") boolean noticesEnabled,
                               @Value("${traced.entitlements.features-enforced:true}") boolean featuresEnforced) {
        this.enforced = enforced;
        this.dryRun = dryRun;
        this.noticesEnabled = noticesEnabled;
        this.featuresEnforced = featuresEnforced;
    }

    public boolean enforced() { return enforced; }

    public boolean dryRun() { return dryRun; }

    public boolean noticesEnabled() { return noticesEnabled; }

    /** A limit or a missing feature is actually refused (otherwise at most logged). */
    public boolean refusing() { return enforced && !dryRun; }

    /** A plan feature the plan lacks (Analytics, Bazar POS) is refused — independent of {@link #refusing()}. */
    public boolean featuresRefusing() { return featuresEnforced; }

    /** Tests only: flip the feature switch for one test. */
    public void setFeaturesEnforcedForTest(boolean featuresEnforced) {
        this.featuresEnforced = featuresEnforced;
    }

    /** Tests only: flip the switches for one test (the properties set the real values). */
    public void setForTest(boolean enforced, boolean dryRun, boolean noticesEnabled) {
        this.enforced = enforced;
        this.dryRun = dryRun;
        this.noticesEnabled = noticesEnabled;
    }
}
