package com.traceability.admin.billing;

import com.traceability.billing.renewal.BillingRenewalSettings;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Super admin A5a — what the panel needs to know about billing's switches, read from the SAME properties billing reads
 * (display + the alert rules' context only; nothing here changes what billing does). The running Kashier mode decides
 * which attempts / notices the alert rules count: a test-mode leftover is never charged by a live run, so it must never
 * page the founders after the switch to live (and the other way round). Mode unset (billing off everywhere) = "live".
 */
@Component
public class AdminBillingSettings {

    private final String runningMode;
    private final BillingRenewalSettings renewals;
    private final boolean downgradeEnabled;
    private final boolean downgradeDryRun;
    private final Duration downgradeMinGrace;
    private final boolean noticesEnabled;
    private final boolean trialEnabled;
    private final boolean keepApplyEnabled;
    private final boolean planHoldShopifyEnabled;

    public AdminBillingSettings(@Value("${traced.billing.kashier.mode:}") String mode,
                                BillingRenewalSettings renewals,
                                @Value("${traced.billing.downgrade.enabled:false}") boolean downgradeEnabled,
                                @Value("${traced.billing.downgrade.dry-run:true}") boolean downgradeDryRun,
                                @Value("${traced.billing.downgrade.min-grace-hours:6}") long downgradeMinGraceHours,
                                @Value("${traced.billing.notices.enabled:false}") boolean noticesEnabled,
                                @Value("${traced.billing.trial.enabled:false}") boolean trialEnabled,
                                @Value("${traced.billing.keep.apply-enabled:false}") boolean keepApplyEnabled,
                                @Value("${traced.billing.keep.plan-hold-shopify-enabled:false}") boolean planHoldShopify) {
        String m = mode == null ? "" : mode.strip().toLowerCase();
        this.runningMode = "test".equals(m) ? "test" : "live";
        this.renewals = renewals;
        this.downgradeEnabled = downgradeEnabled;
        this.downgradeDryRun = downgradeDryRun;
        this.downgradeMinGrace = Duration.ofHours(downgradeMinGraceHours);
        this.noticesEnabled = noticesEnabled;
        this.trialEnabled = trialEnabled;
        this.keepApplyEnabled = keepApplyEnabled;
        this.planHoldShopifyEnabled = planHoldShopify;
    }

    /** 'test' | 'live'. */
    public String runningMode() { return runningMode; }

    /**
     * Billing's own renewal switches (the {@link BillingRenewalSettings} bean the renewal job reads — never re-read here,
     * so the panel can't disagree with the job).
     */
    public boolean renewalsEnabled() { return renewals.enabled(); }

    public boolean renewalsDryRun() { return renewals.dryRun(); }

    /** The daily renewal job really charges. */
    public boolean renewalsCharging() { return renewals.enabled() && !renewals.dryRun(); }

    public boolean downgradeEnabled() { return downgradeEnabled; }

    public boolean downgradeDryRun() { return downgradeDryRun; }

    /** As BillingRecoverySettings.downgradeMinGrace (same property). */
    public Duration downgradeMinGrace() { return downgradeMinGrace; }

    /** The panel's view of the switches (shown on the Subscriptions and Health pages). */
    public Map<String, Object> describe() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("runningMode", runningMode);
        m.put("renewals", !renewalsEnabled() ? "off" : renewalsDryRun() ? "dry_run" : "on");
        m.put("downgrade", !downgradeEnabled ? "off" : downgradeDryRun ? "dry_run" : "on");
        m.put("notices", noticesEnabled ? "on" : "off");
        m.put("trial", trialEnabled ? "on" : "off");
        m.put("keep", keepApplyEnabled ? "on" : "off");
        m.put("planHoldShopify", planHoldShopifyEnabled ? "on" : "off");
        return m;
    }
}
