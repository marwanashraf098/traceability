package com.traceability.billing.receipt;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * Kashier S5b — renders the payment receipt email: ONE bilingual email, Arabic first, then English (like the welcome
 * email). A pure function of a {@link Receipt} (the stored snapshot) and the VAT note: it never sees a card token,
 * agreement id, key or Kashier body. Every value is HTML-escaped. Test-mode charges carry "[TEST]" in the subject and a
 * banner in the body. Titled "Payment receipt" — never a tax invoice.
 */
public final class BillingReceiptEmail {

    private BillingReceiptEmail() {}

    public record Rendered(String subject, String html) {}

    static final String FONT = "'Geist', -apple-system, 'Segoe UI', Roboto, Helvetica, Arial, sans-serif";
    static final String FONT_AR = "Tahoma, 'Segoe UI', Arial, sans-serif";

    /**
     * Super admin A5b — a COPY of an issued receipt: the same immutable snapshot, the subject marked "Copy". Never
     * changes the receipt's own send-once status.
     */
    public static Rendered renderCopy(Receipt r, String vatNoteEn, String vatNoteAr) {
        Rendered m = render(r, vatNoteEn, vatNoteAr);
        String test = r.test() ? "[TEST] " : "";
        String subject = m.subject().startsWith(test) ? m.subject().substring(test.length()) : m.subject();
        return new Rendered(test + "نسخة / Copy · " + subject, m.html());
    }

    public static Rendered render(Receipt r, String vatNoteEn, String vatNoteAr) {
        String test = r.test() ? "[TEST] " : "";
        String subject = test + "إيصال دفع / Payment receipt " + r.receiptNumber() + " · Traced";

        String plan = ReceiptFormat.planName(r.planCode());
        String amountEn = "EGP " + ReceiptFormat.amount(r.amountMinor());
        String amountAr = ReceiptFormat.amount(r.amountMinor()) + " ج.م";
        LocalDate paid = ReceiptFormat.cairoDate(r.paidAt());
        LocalDate from = ReceiptFormat.cairoDate(r.periodStart());
        LocalDate to = ReceiptFormat.periodLastDay(r.periodStart(), r.periodEnd());
        boolean first = "first".equals(r.kind());
        boolean upgrade = "proration".equals(r.kind());   // S7a: a prorated upgrade

        boolean cardCheck = "card_check".equals(r.kind());   // Change card: the 1.00 EGP card check (kept)

        String descEn = cardCheck ? "Traced · Card check" : "Traced " + plan + " plan"
                + (ReceiptFormat.intervalEn(r.interval()).isEmpty() ? "" : " · " + ReceiptFormat.intervalEn(r.interval()))
                + (first ? " · first payment" : upgrade ? " · plan upgrade (remaining days)" : " · renewal");
        String descAr = cardCheck ? "Traced · فحص البطاقة" : "باقة Traced " + plan
                + (ReceiptFormat.intervalAr(r.interval()).isEmpty() ? "" : " · " + ReceiptFormat.intervalAr(r.interval()))
                + (first ? " · أول دفعة" : upgrade ? " · ترقية الباقة (الأيام المتبقية)" : " · تجديد");

        String cardEn = card(r, "Card");
        String cardAr = card(r, "بطاقة");

        List<String[]> ar = new ArrayList<>();
        ar.add(new String[]{"رقم الإيصال", r.receiptNumber()});
        ar.add(new String[]{"تاريخ الدفع", ReceiptFormat.dateAr(paid)});
        if (present(r.billedTo())) ar.add(new String[]{"العميل", r.billedTo()});
        ar.add(new String[]{"الوصف", descAr});
        if (from != null && to != null) {
            ar.add(new String[]{"الفترة", ReceiptFormat.dateAr(from) + " – " + ReceiptFormat.dateAr(to)});
        }
        if (cardAr != null) ar.add(new String[]{"البطاقة", cardAr});
        if (present(r.paymentReference())) ar.add(new String[]{"مرجع الدفع", r.paymentReference()});

        List<String[]> en = new ArrayList<>();
        en.add(new String[]{"Receipt number", r.receiptNumber()});
        en.add(new String[]{"Payment date", ReceiptFormat.dateEn(paid)});
        if (present(r.billedTo())) en.add(new String[]{"Billed to", r.billedTo()});
        en.add(new String[]{"Description", descEn});
        if (from != null && to != null) {
            en.add(new String[]{"Period", ReceiptFormat.dateEn(from) + " – " + ReceiptFormat.dateEn(to)});
        }
        if (cardEn != null) en.add(new String[]{"Card", cardEn});
        if (present(r.paymentReference())) en.add(new String[]{"Payment reference", r.paymentReference()});

        String preheader = "استلمنا دفعتك بقيمة " + amountAr + " لـ" + descAr + ". شكرًا لك. · "
                + "We received your payment of " + amountEn + " for " + descEn + ". Thank you.";

        StringBuilder h = new StringBuilder(8_000);
        h.append("<!DOCTYPE html>\n<html lang=\"ar\">\n<head>\n<meta http-equiv=\"Content-Type\" content=\"text/html; charset=UTF-8\" />\n")
         .append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\" />\n")
         .append("<title>").append(esc(subject)).append("</title>\n</head>\n")
         .append("<body style=\"margin:0; padding:0; background-color:#F4F5F7;\">\n")
         .append("<div style=\"display:none; font-size:1px; color:#F4F5F7; line-height:1px; max-height:0; max-width:0; opacity:0; overflow:hidden;\">")
         .append(esc(preheader)).append("</div>\n")
         .append("<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\" style=\"background-color:#F4F5F7;\"><tr>")
         .append("<td align=\"center\" style=\"padding:32px 16px;\">\n")
         .append("<table role=\"presentation\" width=\"600\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\" style=\"width:600px; max-width:600px;\">\n")
         .append("<tr><td align=\"left\" style=\"padding:0 0 16px 4px; font-family:").append(FONT)
         .append("; font-size:20px; font-weight:bold; letter-spacing:-0.4px; color:#1F2937;\">traced</td></tr>\n");
        if (r.test()) {
            h.append("<tr><td style=\"padding:0 0 12px 0;\"><div style=\"background-color:#FEF3C7; border:1px solid #F59E0B; ")
             .append("border-radius:8px; padding:10px 16px; font-family:").append(FONT)
             .append("; font-size:14px; line-height:22px; color:#92400E; text-align:center;\">")
             .append("[TEST] دفعة تجريبية — لم يتم خصم أي مبلغ · [TEST] Test payment — no money was charged</div></td></tr>\n");
        }
        h.append("<tr><td style=\"background-color:#FFFFFF; border:1px solid #E5E7EB; border-radius:12px;\">\n");
        section(h, "rtl", "right", FONT_AR, "إيصال دفع", "شكرًا لك، استلمنا دفعتك.", "المبلغ", amountAr, vatNoteAr, ar,
                "صادر من Traced. احتفظ بهذه الرسالة لسجلاتك.");
        h.append("<tr><td style=\"padding:0 40px;\"><div style=\"border-top:1px solid #E5E7EB; height:1px; line-height:1px;\">&nbsp;</div></td></tr>\n");
        section(h, "ltr", "left", FONT, "Payment receipt", "Thank you — we received your payment.", "Amount", amountEn,
                vatNoteEn, en, "Issued by Traced. Keep this email for your records.");
        h.append("</td></tr>\n</table>\n</td></tr></table>\n</body>\n</html>\n");
        return new Rendered(subject, h.toString());
    }

    private static void section(StringBuilder h, String dir, String align, String font, String title, String intro,
                                String amountLabel, String amount, String vatNote, List<String[]> rows, String footer) {
        h.append("<table role=\"presentation\" dir=\"").append(dir)
         .append("\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\">\n");
        h.append("<tr><td align=\"").append(align).append("\" style=\"padding:32px 40px 0 40px; font-family:").append(font)
         .append("; font-size:24px; line-height:32px; font-weight:bold; color:#1F2937;\">").append(esc(title)).append("</td></tr>\n");
        h.append("<tr><td align=\"").append(align).append("\" style=\"padding:8px 40px 0 40px; font-family:").append(font)
         .append("; font-size:16px; line-height:26px; color:#4B5563;\">").append(esc(intro)).append("</td></tr>\n");
        h.append("<tr><td align=\"").append(align).append("\" style=\"padding:20px 40px 0 40px; font-family:").append(font)
         .append("; font-size:14px; line-height:22px; color:#6B7280;\">").append(esc(amountLabel)).append("</td></tr>\n");
        h.append("<tr><td align=\"").append(align).append("\" style=\"padding:2px 40px 0 40px; font-family:").append(font)
         .append("; font-size:28px; line-height:36px; font-weight:bold; color:#1F2937;\">").append(esc(amount)).append("</td></tr>\n");
        if (vatNote != null && !vatNote.isBlank()) {
            h.append("<tr><td align=\"").append(align).append("\" style=\"padding:0 40px 0 40px; font-family:").append(font)
             .append("; font-size:13px; line-height:20px; color:#6B7280;\">").append(esc(vatNote)).append("</td></tr>\n");
        }
        h.append("<tr><td style=\"padding:20px 40px 0 40px;\"><table role=\"presentation\" dir=\"").append(dir)
         .append("\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\">\n");
        for (String[] row : rows) {
            h.append("<tr><td align=\"").append(align).append("\" style=\"padding:6px 0; font-family:").append(font)
             .append("; font-size:14px; line-height:22px; color:#6B7280; width:40%; vertical-align:top;\">")
             .append(esc(row[0])).append("</td><td align=\"").append(align).append("\" style=\"padding:6px 0; font-family:")
             .append(font).append("; font-size:14px; line-height:22px; color:#1F2937; vertical-align:top;\">")
             .append(esc(row[1])).append("</td></tr>\n");
        }
        h.append("</table></td></tr>\n");
        h.append("<tr><td align=\"").append(align).append("\" style=\"padding:20px 40px 32px 40px; font-family:").append(font)
         .append("; font-size:13px; line-height:20px; color:#9CA3AF;\">").append(esc(footer)).append("</td></tr>\n");
        h.append("</table>\n");
    }

    /** "Visa •••• 1019"; no brand → "{fallback} •••• 1019"; nothing known → null (row hidden). */
    private static String card(Receipt r, String fallback) {
        boolean brand = present(r.cardBrand());
        boolean last4 = present(r.cardLast4());
        if (!brand && !last4) return null;
        return (brand ? r.cardBrand() : fallback) + (last4 ? " •••• " + r.cardLast4() : "");
    }

    private static boolean present(String s) {
        return s != null && !s.isBlank();
    }

    public static String esc(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&' -> b.append("&amp;");
                case '<' -> b.append("&lt;");
                case '>' -> b.append("&gt;");
                case '"' -> b.append("&quot;");
                case '\'' -> b.append("&#39;");
                default -> b.append(c);
            }
        }
        return b.toString();
    }
}
