package com.traceability.billing.kashier;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;

import java.util.List;

/**
 * Kashier startup guard (S2, TracedEnvironmentPostProcessor pattern; registered in META-INF/spring.factories, runs
 * before any bean or DB connection). Enforced only while billing can be on anywhere — {@code traced.billing.enabled}
 * true OR a non-empty {@code traced.billing.tenants} — so a store with billing off needs no Kashier keys at all.
 * The rules are {@link KashierConfig#problems}; the message names variables and reasons, never a value.
 */
public class KashierConfigPostProcessor implements EnvironmentPostProcessor, Ordered {

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;   // after application.yml is loaded
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment env, SpringApplication application) {
        if (!billingCanBeOn(env)) return;
        List<String> problems = KashierConfig.problems(env);
        if (!problems.isEmpty()) {
            throw new IllegalStateException("Kashier billing is on — refusing to start: " + String.join("; ", problems));
        }
    }

    /** {@code traced.billing.enabled=true} or any tenant listed in {@code traced.billing.tenants}. */
    public static boolean billingCanBeOn(org.springframework.core.env.Environment env) {
        if ("true".equalsIgnoreCase(env.getProperty("traced.billing.enabled", "false").trim())) return true;
        String tenants = env.getProperty("traced.billing.tenants", "");
        return !tenants.isBlank();
    }
}
