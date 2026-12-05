package com.traceability.billing.testtools;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.Locale;

/**
 * Billing test tools (X1–X4, {@code /api/v1/ops/billing/test/**}) — the ONE answer to "are they on?". On only when
 * {@code traced.billing.test-tools.enabled} ({@code TRACED_BILLING_TEST_TOOLS_ENABLED}, default false) is true AND the
 * configured Kashier mode ({@code traced.billing.kashier.mode}, {@code KASHIER_MODE}) is not {@code live}.
 *
 * <p>Live-mode guard, layer 1 (startup): with {@code KASHIER_MODE=live} the tools are OFF whatever the switch says
 * (an ERROR is logged at startup so the leftover switch is noticed; the app still starts — a forgotten test switch
 * must never block a go-live deploy). Layer 2 (per call): {@link BillingTestTools} refuses 409 LIVE_MODE_REFUSED
 * unless the RUNNING Kashier mode is test, before any database or Kashier work.
 */
@Component
public class BillingTestToolsSettings {

    private static final Logger log = LoggerFactory.getLogger(BillingTestToolsSettings.class);

    public static final String SWITCH = "traced.billing.test-tools.enabled";
    static final String MODE = "traced.billing.kashier.mode";

    private final boolean enabled;

    public BillingTestToolsSettings(Environment env) {
        this.enabled = enabled(env);
        if (switchOn(env) && liveConfigured(env)) {
            log.error("TRACED_BILLING_TEST_TOOLS_ENABLED=true is ignored: KASHIER_MODE=live — the billing test tools "
                    + "are OFF. Remove the switch.");
        } else if (enabled) {
            log.warn("billing test tools are ON (/api/v1/ops/billing/test/**, Kashier test mode only)");
        }
    }

    public boolean enabled() {
        return enabled;
    }

    /** Switch on AND the configured Kashier mode isn't live. Depends on the Environment only (fits every slice). */
    public static boolean enabled(Environment env) {
        return switchOn(env) && !liveConfigured(env);
    }

    static boolean switchOn(Environment env) {
        return Boolean.parseBoolean(env.getProperty(SWITCH, "false").strip());
    }

    static boolean liveConfigured(Environment env) {
        return "live".equals(env.getProperty(MODE, "").strip().toLowerCase(Locale.ROOT));
    }
}
