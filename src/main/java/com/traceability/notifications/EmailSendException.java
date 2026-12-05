package com.traceability.notifications;

import java.lang.reflect.Method;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A failed send from {@link SmtpEmailGateway}, classified. Traced talks to Resend over SMTP (not its HTTP API), so a
 * refusal arrives as an SMTP reply ("550 …", "421 …"), not an HTTP status: {@link #reason()} keeps the SMTP reply code
 * and Resend's own error words, sanitized (no address, no key), at most {@link #MAX_REASON} characters.
 * The message never carries the recipient address.
 */
public class EmailSendException extends RuntimeException {

    public static final int MAX_REASON = 200;

    /**
     * QUOTA: Resend's daily / monthly quota (retry, but not before an hour — the daily quota resets at midnight UTC).
     * RATE_LIMITED: too many sends per second, or a 4xx SMTP "try again later". CONNECTION: never reached / timed out.
     * REFUSED: any other reply (5xx). Every kind is retried by the billing sweeps; only the spacing differs.
     */
    public enum Kind { QUOTA, RATE_LIMITED, CONNECTION, REFUSED, UNKNOWN }

    private static final Pattern LEADING_CODE = Pattern.compile("^\\s*([245]\\d\\d)[\\s-]");
    private static final Pattern EMAIL = Pattern.compile("[^\\s<>\"']+@[^\\s<>\"']+");
    /** Resend API keys ("re_…") and anything long and key-like. */
    private static final Pattern KEYISH = Pattern.compile("\\b(re_[A-Za-z0-9_]+|[A-Za-z0-9_\\-]{32,})\\b");
    private static final Pattern UNSAFE = Pattern.compile("[^A-Za-z0-9 _.:,;()/\\-]");

    private final Kind kind;
    private final Integer smtpCode;
    private final String reason;

    public EmailSendException(Kind kind, Integer smtpCode, String reason, Throwable cause) {
        super("email send failed: " + reason, cause);
        this.kind = kind;
        this.smtpCode = smtpCode;
        this.reason = reason;
    }

    public Kind kind() { return kind; }

    public Integer smtpCode() { return smtpCode; }

    /** e.g. "quota smtp 550: daily_quota_exceeded You have reached your daily email sending quota". */
    public String reason() { return reason; }

    /** Classifies whatever the mail sender threw. Never returns null. */
    public static EmailSendException classify(Throwable t) {
        Integer code = null;
        String firstText = null;
        String replyText = null;   // the first message that starts with an SMTP reply code — Resend's own words
        StringBuilder all = new StringBuilder();
        boolean connection = false;
        int depth = 0;
        for (Throwable c = t; c != null && depth < 10; c = c.getCause(), depth++) {
            if (code == null) code = returnCode(c);
            String m = c.getMessage();
            if (m != null && !m.isBlank()) {
                all.append(' ').append(m);
                if (firstText == null) firstText = m;
                Matcher mm = LEADING_CODE.matcher(m);
                if (replyText == null && mm.find()) {
                    replyText = m;
                    if (code == null) code = Integer.valueOf(mm.group(1));
                }
            }
            if (c instanceof java.net.SocketTimeoutException || c instanceof java.net.ConnectException
                    || c instanceof java.net.UnknownHostException || c instanceof java.net.NoRouteToHostException) {
                connection = true;
            }
        }
        String text = replyText != null ? replyText : firstText;
        String low = all.toString().toLowerCase(Locale.ROOT);
        Kind kind;
        if (low.contains("quota")) {
            kind = Kind.QUOTA;
        } else if (low.contains("rate limit") || low.contains("rate_limit") || low.contains("too many")
                || (code != null && code >= 400 && code < 500)) {
            kind = Kind.RATE_LIMITED;
        } else if (connection) {
            kind = Kind.CONNECTION;
        } else if (code != null) {
            kind = Kind.REFUSED;
        } else {
            kind = Kind.UNKNOWN;
        }
        StringBuilder r = new StringBuilder(kind.name().toLowerCase(Locale.ROOT));
        if (code != null) r.append(" smtp ").append(code);
        String words = sanitize(text);
        if (!words.isEmpty()) r.append(": ").append(words);
        else r.append(": ").append(t.getClass().getSimpleName());
        String reason = r.length() > MAX_REASON ? r.substring(0, MAX_REASON) : r.toString();
        return new EmailSendException(kind, code, reason, t);
    }

    /** Address-free, key-free, printable words only. */
    static String sanitize(String text) {
        if (text == null) return "";
        String s = EMAIL.matcher(text).replaceAll("<address>");
        s = KEYISH.matcher(s).replaceAll("<redacted>");
        s = s.replace("<address>", "address").replace("<redacted>", "redacted");
        s = UNSAFE.matcher(s).replaceAll(" ").replaceAll("\\s+", " ").trim();
        return s;
    }

    /** SMTPSendFailedException / SMTPAddressFailedException carry getReturnCode() — read without a compile dependency. */
    private static Integer returnCode(Throwable c) {
        try {
            Method m = c.getClass().getMethod("getReturnCode");
            Object v = m.invoke(c);
            if (v instanceof Integer i && i >= 200 && i < 600) return i;
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // not an SMTP reply exception
        }
        return null;
    }

    /** What a billing row stores as last_send_error: the classified reason, else the exception's class name. */
    public static String describe(Throwable t) {
        if (t instanceof EmailSendException e) return e.reason();
        if (t instanceof java.util.concurrent.ExecutionException && t.getCause() != null) return describe(t.getCause());
        String n = t == null ? "unknown" : t.getClass().getSimpleName();
        return n.length() > MAX_REASON ? n.substring(0, MAX_REASON) : n;
    }

    /** True when the failure is Resend's sending quota. */
    public static boolean isQuota(Throwable t) {
        if (t instanceof java.util.concurrent.ExecutionException && t.getCause() != null) return isQuota(t.getCause());
        return t instanceof EmailSendException e && e.kind() == Kind.QUOTA;
    }
}
