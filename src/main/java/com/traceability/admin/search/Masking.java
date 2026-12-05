package com.traceability.admin.search;

import com.traceability.inventory.ScanInputNormalizer;

/**
 * Super admin A2a — the masked forms of customer data the panel shows (decision 8). A masked value never reveals the
 * length of what it hides (fixed bullet counts) and never more than: a phone's first two and last two national
 * digits, a name's first two letters (first word) and first letter (each other word), an email's first letter, the
 * domain's first letter and the top-level domain. The unmasked value is only ever sent by {@code POST /reveal}
 * (step-up + audit).
 */
public final class Masking {

    private Masking() {}

    private static final String B = "•";

    /** "+20 10• ••• ••12" for an Egyptian mobile; "•••• ••12" for anything else with ≥ 4 digits; else "••••". */
    public static String phone(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String digits = ScanInputNormalizer.foldDigits(raw).replaceAll("[^0-9]", "");
        if (digits.length() < 4) return B.repeat(4);
        String last2 = digits.substring(digits.length() - 2);
        if (digits.length() >= 10) {
            String national = digits.substring(digits.length() - 10);
            if (national.startsWith("1")) {
                return "+20 " + national.substring(0, 2) + B + " " + B.repeat(3) + " " + B.repeat(2) + last2;
            }
        }
        return B.repeat(4) + " " + B.repeat(2) + last2;
    }

    /** "Ah••• M•••" — first word: two letters, each other word: one letter, always three bullets. */
    public static String name(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String[] words = raw.strip().split("\\s+");
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < words.length && i < 4; i++) {
            if (i > 0) b.append(' ');
            b.append(prefix(words[i], i == 0 ? 2 : 1)).append(B.repeat(3));
        }
        return b.toString();
    }

    /** "a•••@g•••.com". */
    public static String email(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String e = raw.strip();
        int at = e.lastIndexOf('@');
        if (at <= 0 || at == e.length() - 1) return B.repeat(3);
        String domain = e.substring(at + 1);
        int dot = domain.lastIndexOf('.');
        String tld = dot > 0 ? domain.substring(dot) : "";
        return prefix(e.substring(0, at), 1) + B.repeat(3) + "@" + prefix(domain, 1) + B.repeat(3) + tld;
    }

    private static String prefix(String word, int codePoints) {
        int n = Math.min(codePoints, word.codePointCount(0, word.length()));
        // A one-letter word shows nothing (else the whole value would be shown).
        if (word.codePointCount(0, word.length()) <= codePoints) n = Math.max(0, n - 1);
        return word.substring(0, word.offsetByCodePoints(0, n));
    }
}
