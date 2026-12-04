package com.traceability.admin.search;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

/**
 * Super admin A2a (decision 8) — a phone or email typed into the search box is stored in admin_audit_log only as
 * HMAC-SHA256(ADMIN_AUDIT_PEPPER, kind + ':' + normalised value) plus a masked form; never as typed.
 *
 * <p>A DEDICATED pepper, not ADMIN_SESSION_PEPPER: the session pepper is rotated to log every admin out (suspected
 * session compromise), and doing that must not break "was this phone searched before?" across the audit log, which has
 * to stay comparable for years; the audit pepper's own rotation is a separate, deliberate act. Unset → search answers
 * 503 ADMIN_SEARCH_NOT_CONFIGURED (nothing else in the panel depends on it, so a missing value never stops the app).
 * Same hash for the same person whatever the typed form: the phone is the V19 canonical, the email lowercase.
 */
@Component
public class SearchTermHasher {

    static final int MIN_CHARS = 32;

    private final String pepper;

    public SearchTermHasher(@Value("${traced.admin.audit-pepper:}") String pepper) {
        this.pepper = pepper == null ? "" : pepper;
    }

    public boolean configured() {
        return pepper.length() >= MIN_CHARS;
    }

    public String hash(String kind, String normalisedValue) {
        if (!configured()) throw new IllegalStateException("ADMIN_AUDIT_PEPPER is not set");
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(pepper.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal((kind + ":" + normalisedValue).getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public String toString() {
        return "SearchTermHasher[configured=" + configured() + "]";
    }
}
