package com.traceability.billing.receipt;

import com.traceability.billing.BillingPeriods;

import java.math.BigDecimal;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * Kashier S5b — the display rules a receipt and the payment history share: Cairo dates, the period's last day, plan /
 * interval names, the amount. Display only — Kashier's wire amount stays KashierAmount's.
 */
public final class ReceiptFormat {

    private ReceiptFormat() {}

    private static final DateTimeFormatter EN_DATE = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.ENGLISH);
    private static final DateTimeFormatter AR_DATE = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.forLanguageTag("ar"));

    /** The Cairo calendar date of an instant. */
    public static LocalDate cairoDate(OffsetDateTime t) {
        return t == null ? null : t.atZoneSameInstant(BillingPeriods.CAIRO).toLocalDate();
    }

    /**
     * The last day a period covers, in Cairo. {@code period_end} is exclusive (the next period starts there): a period
     * from 2 Dec 01:43 to 2 Jan 01:43 covers 2 Dec – 1 Jan.
     */
    public static LocalDate periodLastDay(OffsetDateTime start, OffsetDateTime end) {
        if (end == null) return null;
        LocalDate last = cairoDate(end).minusDays(1);
        LocalDate first = cairoDate(start);
        return first != null && last.isBefore(first) ? first : last;
    }

    public static String dateEn(LocalDate d) {
        return d == null ? "" : EN_DATE.format(d);
    }

    /** Arabic month names, Western digits (the dashboard shows the same). */
    public static String dateAr(LocalDate d) {
        return d == null ? "" : AR_DATE.withDecimalStyle(java.time.format.DecimalStyle.STANDARD).format(d);
    }

    /** "1,999.00" — grouping, always two decimals. */
    public static String amount(long minor) {
        DecimalFormat f = new DecimalFormat("#,##0.00", DecimalFormatSymbols.getInstance(Locale.ENGLISH));
        return f.format(BigDecimal.valueOf(minor, 2));
    }

    public static String planName(String code) {
        if (code == null || code.isBlank()) return "";
        return code.substring(0, 1).toUpperCase(Locale.ROOT) + code.substring(1).toLowerCase(Locale.ROOT);
    }

    static String intervalEn(String interval) {
        return "year".equals(interval) ? "yearly" : "month".equals(interval) ? "monthly" : "";
    }

    static String intervalAr(String interval) {
        return "year".equals(interval) ? "سنوي" : "month".equals(interval) ? "شهري" : "";
    }
}
