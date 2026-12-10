package com.traceability.billing.kashier;

import com.traceability.security.TracedEnvironmentPostProcessor;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.core.env.Environment;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Everything the Kashier client needs, read from configuration only — never from a request.
 *
 * <p>{@code KASHIER_MODE} = test | live picks the hosts ({@link KashierMode}) and which keys are read:
 * {@code KASHIER_TEST_*} or {@code KASHIER_LIVE_*} (MERCHANT_ID, PAYMENT_API_KEY, SECRET_KEY). The other mode's keys
 * are never read. The rules ({@link #problems}) are enforced at startup by {@link KashierConfigPostProcessor} while
 * billing is on anywhere, and again by {@link #from} — a config that breaks one is never built.
 *
 * <p>{@link #toString()} never prints a key.
 */
public record KashierConfig(KashierMode mode,
                            String merchantId,
                            String paymentApiKey,
                            String secretKey,
                            long maxAmountMinor,
                            URI serverWebhookUrl,
                            URI merchantRedirectUrl,
                            Duration connectTimeout,
                            Duration readTimeout,
                            boolean saveCardEnabled) {

    /**
     * Without the save-card switch (every caller before 2026-12-10): saving the card is ON — the hosted page asks Kashier
     * to tokenise the card (saveCard forced + a RECURRING agreement).
     */
    public KashierConfig(KashierMode mode, String merchantId, String paymentApiKey, String secretKey, long maxAmountMinor,
                         URI serverWebhookUrl, URI merchantRedirectUrl, Duration connectTimeout, Duration readTimeout) {
        this(mode, merchantId, paymentApiKey, secretKey, maxAmountMinor, serverWebhookUrl, merchantRedirectUrl,
                connectTimeout, readTimeout, true);
    }

    static final String P = "traced.billing.kashier.";
    public static final String MODE = P + "mode";
    public static final String ALLOW_TEST_IN_PRODUCTION = P + "allow-test-in-production";
    public static final String MAX_AMOUNT_EGP = P + "max-amount-egp";
    public static final String SERVER_WEBHOOK_URL = P + "server-webhook-url";
    public static final String MERCHANT_REDIRECT_URL = P + "merchant-redirect-url";
    public static final String CONNECT_TIMEOUT = P + "connect-timeout";
    public static final String READ_TIMEOUT = P + "read-timeout";
    /**
     * KASHIER_SAVE_CARD_ENABLED (default true). False = the fallback while Kashier hasn't enabled tokenisation on the
     * account: the hosted page takes a one-time payment and saves no card (no saveCard / retrieveSavedCard /
     * interactionSource / agreement in the session); a PAID session without a card then activates normally.
     */
    public static final String SAVE_CARD_ENABLED = P + "save-card-enabled";

    /** Where Traced receives Kashier's server webhooks (S3, KashierWebhookController). */
    public static final String WEBHOOK_PATH = "/api/v1/billing/kashier/webhook";

    /** Default hard cap: 30,000 EGP. */
    public static final long DEFAULT_MAX_AMOUNT_EGP = 30_000;

    /** Builds the config for the configured mode; refuses (naming variables, never values) when a rule is broken. */
    public static KashierConfig from(Environment env) {
        List<String> problems = problems(env);
        if (!problems.isEmpty()) {
            throw new IllegalStateException("Kashier configuration refused: " + String.join("; ", problems));
        }
        KashierMode mode = KashierMode.parse(env.getProperty(MODE));
        String seg = P + mode.propertySegment() + ".";
        return new KashierConfig(mode,
                env.getProperty(seg + "merchant-id").trim(),
                env.getProperty(seg + "payment-api-key").trim(),
                env.getProperty(seg + "secret-key").trim(),
                Long.parseLong(env.getProperty(MAX_AMOUNT_EGP, String.valueOf(DEFAULT_MAX_AMOUNT_EGP)).trim()) * 100,
                URI.create(env.getProperty(SERVER_WEBHOOK_URL).trim()),
                URI.create(env.getProperty(MERCHANT_REDIRECT_URL).trim()),
                duration(env.getProperty(CONNECT_TIMEOUT), Duration.ofSeconds(5)),
                duration(env.getProperty(READ_TIMEOUT), Duration.ofSeconds(20)),
                !"false".equalsIgnoreCase(env.getProperty(SAVE_CARD_ENABLED, "true").trim()));
    }

    /**
     * Every rule, as messages that name the variable and the reason — never the value:
     * mode test | live; live only with TRACED_ENVIRONMENT=production; test in production only with
     * KASHIER_ALLOW_TEST_IN_PRODUCTION=true; the mode's three keys set; the secret key's prefix matches the mode;
     * a positive whole-EGP cap; absolute http(s) URLs (https in production); readable timeouts.
     */
    public static List<String> problems(Environment env) {
        List<String> problems = new ArrayList<>();
        boolean production = TracedEnvironmentPostProcessor.isProduction(env);
        KashierMode mode = KashierMode.parse(env.getProperty(MODE));
        if (mode == null) {
            problems.add(blank(env.getProperty(MODE)) ? "KASHIER_MODE is not set (test | live)"
                    : "KASHIER_MODE must be 'test' or 'live'");
            return problems;   // which keys to check depends on the mode
        }
        if (mode == KashierMode.LIVE && !production) {
            problems.add("KASHIER_MODE=live is only allowed with TRACED_ENVIRONMENT=production");
        }
        if (mode == KashierMode.TEST && production
                && !"true".equalsIgnoreCase(env.getProperty(ALLOW_TEST_IN_PRODUCTION, "false").trim())) {
            problems.add("KASHIER_MODE=test in production needs KASHIER_ALLOW_TEST_IN_PRODUCTION=true");
        }
        String seg = P + mode.propertySegment() + ".";
        String ev = mode.envPrefix();
        required(problems, ev + "MERCHANT_ID", env.getProperty(seg + "merchant-id"));
        required(problems, ev + "PAYMENT_API_KEY", env.getProperty(seg + "payment-api-key"));
        String secret = env.getProperty(seg + "secret-key");
        if (required(problems, ev + "SECRET_KEY", secret) && !secret.trim().startsWith(mode.secretKeyPrefix())) {
            problems.add(ev + "SECRET_KEY does not start with " + mode.secretKeyPrefix());
        }
        String cap = env.getProperty(MAX_AMOUNT_EGP, String.valueOf(DEFAULT_MAX_AMOUNT_EGP));
        try {
            long egp = Long.parseLong(cap.trim());
            if (egp < 1 || egp > 10_000_000) problems.add("KASHIER_MAX_AMOUNT_EGP must be between 1 and 10,000,000");
        } catch (NumberFormatException e) {
            problems.add("KASHIER_MAX_AMOUNT_EGP is not a whole number of EGP");
        }
        url(problems, "KASHIER_SERVER_WEBHOOK_URL", env.getProperty(SERVER_WEBHOOK_URL), production);
        url(problems, "KASHIER_MERCHANT_REDIRECT_URL", env.getProperty(MERCHANT_REDIRECT_URL), production);
        timeout(problems, "KASHIER_CONNECT_TIMEOUT", env.getProperty(CONNECT_TIMEOUT));
        timeout(problems, "KASHIER_READ_TIMEOUT", env.getProperty(READ_TIMEOUT));
        return problems;
    }

    private static boolean blank(String v) { return v == null || v.isBlank(); }

    private static boolean required(List<String> problems, String name, String value) {
        if (blank(value)) {
            problems.add(name + " is not set");
            return false;
        }
        return true;
    }

    private static void url(List<String> problems, String name, String value, boolean production) {
        if (!required(problems, name, value)) return;
        try {
            URI u = URI.create(value.trim());
            String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
            if (!u.isAbsolute() || u.getHost() == null || !(scheme.equals("https") || scheme.equals("http"))) {
                problems.add(name + " is not an absolute http(s) URL");
            } else if (production && !scheme.equals("https")) {
                problems.add(name + " must be https in production");
            }
        } catch (IllegalArgumentException e) {
            problems.add(name + " is not a valid URL");
        }
    }

    private static void timeout(List<String> problems, String name, String value) {
        if (blank(value)) return;   // default
        try {
            Duration d = DurationStyle.detectAndParse(value.trim());
            if (d.isNegative() || d.isZero() || d.compareTo(Duration.ofSeconds(120)) > 0) {
                problems.add(name + " must be between 1 ms and 120 s");
            }
        } catch (IllegalArgumentException e) {
            problems.add(name + " is not a duration");
        }
    }

    private static Duration duration(String value, Duration dflt) {
        return blank(value) ? dflt : DurationStyle.detectAndParse(value.trim());
    }

    /** Never prints a key. */
    @Override
    public String toString() {
        return "KashierConfig[mode=" + mode + ", merchantId=" + (merchantId == null ? "unset" : "set")
                + ", paymentApiKey=" + (paymentApiKey == null ? "unset" : "[redacted]")
                + ", secretKey=" + (secretKey == null ? "unset" : "[redacted]")
                + ", maxAmountMinor=" + maxAmountMinor + "]";
    }
}
