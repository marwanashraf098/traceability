package com.traceability.admin.snapshot;

import java.util.regex.Pattern;

/**
 * Super admin A3p — the ONE scrub for error text stored in {@code admin_tenant_snapshot} (the Stock sync row's last
 * error message). Strips anything that looks like a credential or a URL query string, then caps the length. Applied
 * only to what is stored; the live drill-down is unchanged.
 */
public final class SnapshotErrorText {

    public static final int MAX_CHARS = 300;
    static final String REDACTED = "[redacted]";

    /** Shopify tokens / secrets (shpat_, shpca_, shpss_, shppa_, shpua_ …). */
    private static final Pattern SHOPIFY_TOKEN = Pattern.compile("(?i)\\bshp[a-z]{2}_[A-Za-z0-9_\\-]*");
    /** Authorization schemes followed by a credential. */
    private static final Pattern AUTH = Pattern.compile("(?i)\\b(Bearer|Basic|Token)\\s+[^\\s,;\"']+");
    /** key=value headers / params that carry a credential. */
    private static final Pattern SECRET_KV = Pattern.compile(
            "(?i)\\b(access[_-]?token|refresh[_-]?token|api[_-]?key|apikey|client[_-]?secret|secret|password|token)"
                    + "(\\s*[=:]\\s*)[^\\s,;&\"']+");
    /** A query string: from '?' up to whitespace, when it carries at least one key=value. */
    private static final Pattern QUERY = Pattern.compile("\\?[^\\s\"'?]*=[^\\s\"']*");

    private SnapshotErrorText() {}

    public static String scrub(String s) {
        if (s == null) return null;
        String out = SHOPIFY_TOKEN.matcher(s).replaceAll(REDACTED);
        out = AUTH.matcher(out).replaceAll("$1 " + REDACTED);
        out = SECRET_KV.matcher(out).replaceAll("$1$2" + REDACTED);
        out = QUERY.matcher(out).replaceAll("?" + REDACTED);
        if (out.length() > MAX_CHARS) out = out.substring(0, MAX_CHARS);
        return out;
    }
}
