package com.traceability.billing;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;

/**
 * Sets {@link BillingLaunch#paidPlansStart} from {@code traced.billing.paid-start-date} (env
 * TRACED_BILLING_PAID_START_DATE, ISO YYYY-MM-DD, default 2026-12-10). Applied twice on purpose: as an
 * EnvironmentPostProcessor (META-INF/spring.factories) — before any bean or startup job can read the date — and as a
 * bean that logs it and puts the default back when the context closes (tests run several contexts in one JVM). A
 * malformed value stops startup. Everything that uses the paid start date reads it through BillingLaunch: Entitlements
 * rule 5, the 03:00 D + 1 move (trial-end job), the paid-start-day bar / popup and its deadline text, the
 * announcement, the signup rule max(date, signup + 14), the trial backfill and the admin billing-day view.
 */
@Component
public class BillingLaunchConfig implements EnvironmentPostProcessor, Ordered, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(BillingLaunchConfig.class);
    public static final String PROPERTY = "traced.billing.paid-start-date";

    /** For spring.factories (the post-processor instance). */
    public BillingLaunchConfig() {}

    /** The bean: the environment is final by now — apply (again) and log. */
    @org.springframework.beans.factory.annotation.Autowired
    public BillingLaunchConfig(Environment env) {
        LocalDate d = apply(env);
        log.info("Billing paid start date (existing merchants): {} — Free from {} 03:00 Africa/Cairo for stores with no "
                + "subscription", d, d.plusDays(1));
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;   // after application.yml is loaded
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment env, SpringApplication application) {
        apply(env);
    }

    static LocalDate apply(Environment env) {
        String raw = env.getProperty(PROPERTY, BillingLaunch.DEFAULT_PAID_PLANS_START.toString());
        LocalDate d;
        try {
            d = LocalDate.parse(raw.trim());
        } catch (DateTimeParseException e) {
            throw new IllegalStateException(PROPERTY + " must be YYYY-MM-DD (TRACED_BILLING_PAID_START_DATE)");
        }
        BillingLaunch.configure(d);
        return d;
    }

    @Override
    public void destroy() {
        BillingLaunch.configure(BillingLaunch.DEFAULT_PAID_PLANS_START);
    }
}
