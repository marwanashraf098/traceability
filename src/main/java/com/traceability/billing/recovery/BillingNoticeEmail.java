package com.traceability.billing.recovery;

import com.fasterxml.jackson.databind.JsonNode;
import com.traceability.billing.BillingLaunch;
import com.traceability.billing.receipt.BillingReceiptEmail;
import com.traceability.billing.receipt.ReceiptFormat;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DecimalStyle;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Kashier S6a — renders an owner notice (payment failed, moved to Free, card expiring) as ONE bilingual email, Arabic
 * first, "[TEST]" for test mode. Built from the stored notice payload only (amount, plan, card brand + last 4, the
 * downgrade instant, the expiry month) — never a token, agreement id, key or Kashier body.
 *
 * <p>The downgrade time is exact, in Cairo: "tonight at 3:00 AM (Cairo time), Friday 4 December" /
 * "الليلة الساعة 3 الفجر (بتوقيت القاهرة)، الجمعة 4 ديسمبر" when it is at most 24 h after {@code now}, else
 * "at 3:00 AM (Cairo time) on Saturday 5 December".
 */
public final class BillingNoticeEmail {

    public record Rendered(String subject, String html) {}

    private static final String FONT = "'Geist', -apple-system, 'Segoe UI', Roboto, Helvetica, Arial, sans-serif";
    private static final String FONT_AR = "Tahoma, 'Segoe UI', Arial, sans-serif";
    private static final DateTimeFormatter EN_DAY = DateTimeFormatter.ofPattern("EEEE d MMMM", Locale.ENGLISH);
    private static final DateTimeFormatter AR_DAY = DateTimeFormatter.ofPattern("EEEE d MMMM", Locale.forLanguageTag("ar"))
            .withDecimalStyle(DecimalStyle.STANDARD);

    private BillingNoticeEmail() {}

    public static Rendered render(String kind, JsonNode payload, boolean test, Instant now, String billingUrl) {
        String prefix = test ? "[TEST] " : "";
        return switch (kind) {
            case "payment_failed" -> paymentFailed(prefix, payload, test, now, billingUrl);
            case "downgraded" -> downgraded(prefix, payload, test, billingUrl);
            case "card_expiring" -> cardExpiring(prefix, payload, test, billingUrl);
            case "limit_80", "limit_100" -> planLimit(prefix, "limit_100".equals(kind), payload, test, billingUrl);
            case "downgrade_scheduled" -> downgradeScheduled(prefix, payload, test, billingUrl);
            case "cancel_scheduled" -> cancelScheduled(prefix, payload, test, billingUrl);
            case "keep_reminder" -> keepReminder(prefix, payload, test, billingUrl);
            case "pieces_held" -> piecesHeld(prefix, payload, test, billingUrl);
            case "plan_restored" -> planRestored(prefix, payload, test, billingUrl);
            case "trial_reminder" -> trialReminder(prefix, payload, test, billingUrl);
            case "trial_ended" -> trialEnded(prefix, payload, test, billingUrl);
            case "owner_reminder" -> ownerReminder(prefix, payload, test, billingUrl);
            case "trial_extended" -> trialExtended(prefix, payload, test, billingUrl);
            case "complimentary_period" -> complimentaryPeriod(prefix, payload, test, billingUrl);
            case "cancel_undone" -> cancelUndone(prefix, payload, test, billingUrl);
            default -> throw new IllegalArgumentException("unknown notice kind");
        };
    }

    // ── the three notices ─────────────────────────────────────────────────────

    private static Rendered paymentFailed(String prefix, JsonNode p, boolean test, Instant now, String url) {
        boolean chargeback = "chargeback".equals(text(p, "reason"));
        String subject = prefix + (chargeback
                ? "تعذّر تحصيل دفعتك لـ Traced / We couldn't collect your Traced payment"
                : "تعذّر تجديد اشتراكك في Traced / We couldn't renew your Traced subscription");
        Instant at = instant(p, "downgrade_at");
        String plan = ReceiptFormat.planName(text(p, "plan_code"));
        long amount = p.path("amount_minor").asLong(0);

        List<String[]> ar = new ArrayList<>();
        List<String[]> en = new ArrayList<>();
        ar.add(row("الباقة", "Traced " + plan));
        en.add(row("Plan", "Traced " + plan));
        if (amount > 0) {
            ar.add(row("المبلغ", ReceiptFormat.amount(amount) + " ج.م"));
            en.add(row("Amount", "EGP " + ReceiptFormat.amount(amount)));
        }
        String cardAr = card(p, "بطاقة");
        String cardEn = card(p, "Card");
        if (cardEn != null) {
            ar.add(row("البطاقة", cardAr));
            en.add(row("Card", cardEn));
        }
        String whenAr = at == null ? "" : downgradeAr(at, now);
        String whenEn = at == null ? "" : downgradeEn(at, now);

        String introAr = chargeback
                ? "تم استرجاع دفعتك الأخيرة لـ Traced من خلال البنك، لذلك لم نستلم قيمة اشتراكك."
                : "حاولنا تجديد اشتراكك لكن البنك رفض العملية على بطاقتك المحفوظة.";
        String introEn = chargeback
                ? "Your last Traced payment was reversed by your bank, so your subscription isn't paid."
                : "We tried to renew your subscription, but your bank declined the charge on your saved card.";
        String nextAr = at == null ? "" : "سينتقل حسابك إلى الباقة المجانية " + whenAr + " ما لم تتم عملية الدفع قبل ذلك. "
                + (chargeback ? "تواصل معنا لتسوية الدفعة." : "ادفع الآن من الإعدادات ← الفوترة.")
                + " لن يتم حذف أي شيء من بياناتك.";
        String nextEn = at == null ? "" : "Your account moves to the Free plan " + whenEn + " unless the payment is made "
                + "before then. " + (chargeback ? "Contact us to settle the payment." : "Pay now from Settings → Billing.")
                + " Nothing in your account is deleted.";
        return new Rendered(subject, page(subject, test,
                chargeback ? "لم يتم تحصيل الدفعة" : "تعذّر تجديد الاشتراك", introAr, nextAr, ar,
                chargeback ? "Payment not collected" : "Renewal failed", introEn, nextEn, en,
                chargeback ? null : "ادفع الآن", chargeback ? null : "Pay now", url));
    }

    private static Rendered downgraded(String prefix, JsonNode p, boolean test, String url) {
        String subject = prefix + "تم نقل حسابك إلى الباقة المجانية / Your Traced account moved to the Free plan";
        String plan = ReceiptFormat.planName(text(p, "plan_code"));
        List<String[]> ar = new ArrayList<>();
        List<String[]> en = new ArrayList<>();
        if (!plan.isEmpty()) {
            ar.add(row("الباقة السابقة", "Traced " + plan));
            en.add(row("Previous plan", "Traced " + plan));
        }
        ar.add(row("الباقة الحالية", "Traced Free"));
        en.add(row("Current plan", "Traced Free"));
        return new Rendered(subject, page(subject, test,
                "حسابك الآن على الباقة المجانية",
                "لم نستلم دفعة اشتراكك، لذلك نقلنا حسابك إلى الباقة المجانية.",
                "لم يتم حذف أي شيء — كل بياناتك ومخزونك كما هي. يمكنك الاشتراك مرة أخرى في أي وقت من الإعدادات ← الفوترة.", ar,
                "Your account is now on the Free plan",
                "We didn't receive your subscription payment, so your account moved to the Free plan.",
                "Nothing was deleted — your data and stock are all still there. Subscribe again any time from "
                        + "Settings → Billing.", en,
                "اشترك مرة أخرى", "Subscribe again", url));
    }

    // ── S7a: scheduled plan change / cancel ─────────────────────────────────────

    private static Rendered downgradeScheduled(String prefix, JsonNode p, boolean test, String url) {
        String subject = prefix + "تم جدولة تغيير باقتك في Traced / Your Traced plan change is scheduled";
        String from = ReceiptFormat.planName(text(p, "from_plan_code"));
        String to = ReceiptFormat.planName(text(p, "plan_code"));
        boolean yearly = "year".equals(text(p, "interval"));
        long amount = p.path("amount_minor").asLong(0);
        Instant at = instant(p, "effective_at");
        LocalDate day = at == null ? null : at.atZone(BillingLaunch.CAIRO).toLocalDate();
        List<String[]> ar = new ArrayList<>();
        List<String[]> en = new ArrayList<>();
        if (!from.isEmpty()) {
            ar.add(row("الباقة الحالية", "Traced " + from));
            en.add(row("Current plan", "Traced " + from));
        }
        ar.add(row("الباقة الجديدة", "Traced " + to + (yearly ? " · سنوي" : " · شهري")));
        en.add(row("New plan", "Traced " + to + (yearly ? " · yearly" : " · monthly")));
        if (amount > 0) {
            ar.add(row("سعر التجديد", ReceiptFormat.amount(amount) + " ج.م"));
            en.add(row("Renewal price", "EGP " + ReceiptFormat.amount(amount)));
        }
        if (day != null) {
            ar.add(row("يبدأ في", ReceiptFormat.dateAr(day)));
            en.add(row("Starts on", ReceiptFormat.dateEn(day)));
        }
        boolean admin = "admin".equals(text(p, "source"));
        if (admin) {
            // A5b — scheduled by Traced on the merchant's behalf: say what happens and when, never "you changed".
            String dayEn = day == null ? "the end of your paid period" : ReceiptFormat.dateEn(day);
            String dayAr = day == null ? "نهاية الفترة المدفوعة" : ReceiptFormat.dateAr(day);
            return new Rendered(subject, page(subject, test,
                    "ستتغير باقتك في " + dayAr,
                    "ستبقى على باقتك الحالية حتى " + dayAr + "، ثم يتم التجديد على الباقة الجديدة.",
                    "لأي استفسار تواصل معنا، أو راجع الإعدادات ← الفوترة.", ar,
                    "Your plan will change on " + dayEn,
                    "You keep your current plan until " + dayEn + ", then you renew on the new plan.",
                    "Questions? Reply to this email or open Settings → Billing.", en,
                    "الفوترة", "Billing", url));
        }
        return new Rendered(subject, page(subject, test,
                "تم جدولة تغيير الباقة",
                "ستبقى على باقتك الحالية حتى نهاية الفترة المدفوعة، ثم يتم التجديد على الباقة الجديدة.",
                "يمكنك التراجع عن التغيير قبل ذلك من الإعدادات ← الفوترة.", ar,
                "Your plan change is scheduled",
                "You keep your current plan until the end of the paid period, then you renew on the new plan.",
                "You can undo this before then from Settings → Billing.", en,
                "الفوترة", "Billing", url));
    }

    private static Rendered cancelScheduled(String prefix, JsonNode p, boolean test, String url) {
        String subject = prefix + "سينتهي اشتراكك في Traced / Your Traced subscription will end";
        String plan = ReceiptFormat.planName(text(p, "plan_code"));
        boolean shopify = "shopify_uninstall".equals(text(p, "source"));
        Instant at = instant(p, "effective_at");
        LocalDate day = at == null ? null : at.atZone(BillingLaunch.CAIRO).toLocalDate();
        List<String[]> ar = new ArrayList<>();
        List<String[]> en = new ArrayList<>();
        if (!plan.isEmpty()) {
            ar.add(row("الباقة", "Traced " + plan));
            en.add(row("Plan", "Traced " + plan));
        }
        if (day != null) {
            ar.add(row("الانتقال إلى المجانية في", ReceiptFormat.dateAr(day)));
            en.add(row("Moves to Free on", ReceiptFormat.dateEn(day)));
        }
        boolean admin = "admin".equals(text(p, "source"));
        // A5b — an admin cancel is worded neutrally: when it ends, never "you cancelled".
        String introAr = shopify
                ? "تم حذف تطبيق Traced من متجرك على Shopify، لذلك لن يتم تجديد اشتراكك."
                : admin
                ? "سينتهي اشتراكك في " + (day == null ? "نهاية الفترة المدفوعة" : ReceiptFormat.dateAr(day)) + "."
                : "تم إلغاء اشتراكك ولن يتم تجديده.";
        String introEn = shopify
                ? "The Traced app was uninstalled from your Shopify store, so your subscription won't renew."
                : admin
                ? "Your subscription will end on " + (day == null ? "the end of your paid period" : ReceiptFormat.dateEn(day)) + "."
                : "Your subscription was cancelled and won't renew.";
        return new Rendered(subject, page(subject, test,
                "لن يتم تجديد اشتراكك", introAr,
                "ستحتفظ بباقتك حتى نهاية الفترة المدفوعة، ثم ينتقل حسابك إلى الباقة المجانية. لن يتم خصم أي مبلغ آخر، "
                        + "ولن يتم حذف أي شيء من بياناتك. يمكنك التراجع قبل ذلك من الإعدادات ← الفوترة.", ar,
                "Your subscription won't renew", introEn,
                "You keep your plan until the end of the paid period, then your account moves to the Free plan. "
                        + "Nothing more is charged and nothing in your account is deleted. You can undo this before "
                        + "then from Settings → Billing.", en,
                "الفوترة", "Billing", url));
    }

    private static Rendered cardExpiring(String prefix, JsonNode p, boolean test, String url) {
        String subject = prefix + "بطاقتك المحفوظة ستنتهي قريبًا / Your saved card expires soon";
        String expiry = String.format("%02d/%d", p.path("exp_month").asInt(), p.path("exp_year").asInt());
        Instant renewal = instant(p, "renewal_at");
        LocalDate day = renewal == null ? null : renewal.atZone(BillingLaunch.CAIRO).toLocalDate();
        List<String[]> ar = new ArrayList<>();
        List<String[]> en = new ArrayList<>();
        String cardAr = card(p, "بطاقة");
        String cardEn = card(p, "Card");
        if (cardEn != null) {
            ar.add(row("البطاقة", cardAr));
            en.add(row("Card", cardEn));
        }
        ar.add(row("تنتهي في", expiry));
        en.add(row("Expires", expiry));
        if (day != null) {
            ar.add(row("التجديد القادم", ReceiptFormat.dateAr(day)));
            en.add(row("Next renewal", ReceiptFormat.dateEn(day)));
        }
        // Change card: queued while TRACED_BILLING_CARD_UPDATE_ENABLED was on → the button opens the Payment method card.
        if (p.path("can_change_card").asBoolean(false)) {
            return new Rendered(subject, page(subject, test,
                    "بطاقتك المحفوظة ستنتهي قبل التجديد القادم",
                    "البطاقة التي نجدد بها اشتراكك في Traced ستنتهي صلاحيتها قبل موعد التجديد القادم.",
                    "غيّر بطاقتك قبل ذلك حتى يتم التجديد بدون مشاكل.", ar,
                    "Your saved card expires before your next renewal",
                    "The card we renew your Traced subscription with expires before your next renewal date.",
                    "Change your card before then so the renewal goes through.", en,
                    "غيّر بطاقتك", "Change your card", url == null ? null : url + "#payment-method"));
        }
        return new Rendered(subject, page(subject, test,
                "بطاقتك المحفوظة ستنتهي قبل التجديد القادم",
                "البطاقة التي نجدد بها اشتراكك في Traced ستنتهي صلاحيتها قبل موعد التجديد القادم.",
                "إذا لم تنجح عملية التجديد، يمكنك الدفع ببطاقة أخرى من الإعدادات ← الفوترة.", ar,
                "Your saved card expires before your next renewal",
                "The card we renew your Traced subscription with expires before your next renewal date.",
                "If the renewal doesn't go through, you can pay with another card from Settings → Billing.", en,
                null, null, url));
    }

    /** Kashier S6b — 80 % / 100 % of a plan limit (payload: dimension, used, limit, plan_code). */
    private static Rendered planLimit(String prefix, boolean full, JsonNode p, boolean test, String url) {
        String subject = prefix + (full
                ? "وصلت إلى حد باقتك / You've reached your plan limit"
                : "اقتربت من حد باقتك / You're close to your plan limit");
        String dim = text(p, "dimension");
        long used = p.path("used").asLong(0);
        long limit = p.path("limit").asLong(0);
        String plan = ReceiptFormat.planName(text(p, "plan_code"));
        String whatEn = switch (dim) {
            case "pieces" -> "Pieces in stock";
            case "users" -> "Users";
            case "locations" -> "Locations";
            default -> dim;
        };
        String whatAr = switch (dim) {
            case "pieces" -> "القطع في المخزون";
            case "users" -> "المستخدمون";
            case "locations" -> "المواقع";
            default -> dim;
        };
        List<String[]> ar = new ArrayList<>();
        List<String[]> en = new ArrayList<>();
        if (!plan.isEmpty()) {
            ar.add(row("الباقة", "Traced " + plan));
            en.add(row("Plan", "Traced " + plan));
        }
        ar.add(row(whatAr, used + " / " + limit));
        en.add(row(whatEn, used + " of " + limit));
        String nextAr = full
                ? "لن تتمكن من إضافة المزيد حتى تقوم بترقية باقتك. كل ما هو موجود بالفعل يعمل كالمعتاد — التغليف والمرتجعات والنقل لا تتوقف."
                : "عند الوصول إلى الحد لن تتمكن من إضافة المزيد. يمكنك الترقية في أي وقت من الإعدادات ← الفوترة.";
        String nextEn = full
                ? "You can't add more until you upgrade your plan. Everything already in Traced keeps working — packing, "
                        + "returns and transfers never stop."
                : "Once you reach the limit you won't be able to add more. You can upgrade any time from Settings → Billing.";
        return new Rendered(subject, page(subject, test,
                full ? "وصلت إلى حد باقتك" : "اقتربت من حد باقتك",
                full ? "وصل استخدامك إلى الحد الذي تسمح به باقتك." : "استخدمت 80% أو أكثر مما تسمح به باقتك.",
                nextAr, ar,
                full ? "You've reached your plan limit" : "You're close to your plan limit",
                full ? "Your usage has reached what your plan allows." : "You've used 80% or more of what your plan allows.",
                nextEn, en,
                "ترقية الباقة", "Upgrade your plan", url));
    }

    // ── Kashier S7b — choose what to keep ──────────────────────────────────────

    /** Before the boundary: what would be put aside (payload: plan_code, at, hold_pieces, deactivate_users,
     *  archive_locations). */
    private static Rendered keepReminder(String prefix, JsonNode p, boolean test, String url) {
        String subject = prefix + "اختر ما تحتفظ به في باقتك الجديدة / Choose what to keep on your new plan";
        String plan = ReceiptFormat.planName(text(p, "plan_code"));
        Instant at = instant(p, "at");
        List<String[]> ar = new ArrayList<>();
        List<String[]> en = new ArrayList<>();
        if (!plan.isEmpty()) { ar.add(row("الباقة الجديدة", "Traced " + plan)); en.add(row("New plan", "Traced " + plan)); }
        if (at != null) {
            LocalDate day = at.atZone(BillingLaunch.CAIRO).toLocalDate();
            ar.add(row("يبدأ في", ReceiptFormat.dateAr(day)));
            en.add(row("Starts", ReceiptFormat.dateEn(day)));
        }
        addCounts(p, "hold_pieces", "deactivate_users", "archive_locations", ar, en, "ستُحجز", "Held");
        return new Rendered(subject, page(subject, test,
                "باقتك الجديدة لا تشمل كل ما لديك",
                "عند بدء باقتك الجديدة سيتم حجز ما يزيد عن حدودها — لا يُحذف شيء.",
                "اختر ما تحتفظ به من الإعدادات ← الفوترة. إذا لم تختر، نحتفظ بأقدم القطع وبالمالك والمستودع الرئيسي.", ar,
                "Your new plan doesn't cover everything you have",
                "When your new plan starts, what's over its limits will be put aside — nothing is deleted.",
                "Choose what to keep from Settings → Billing. If you don't choose, we keep your oldest pieces, the owner "
                        + "and your main warehouse.", en,
                "اختر ما تحتفظ به", "Choose what to keep", url));
    }

    /** After the boundary: what was put aside (payload: plan_code, held_pieces, deactivated_users, archived_locations,
     *  variants[{name, count}], more_variants). */
    private static Rendered piecesHeld(String prefix, JsonNode p, boolean test, String url) {
        String subject = prefix + "تم حجز بعض المخزون بسبب باقتك / Some stock is held by your plan";
        String plan = ReceiptFormat.planName(text(p, "plan_code"));
        List<String[]> ar = new ArrayList<>();
        List<String[]> en = new ArrayList<>();
        if (!plan.isEmpty()) { ar.add(row("الباقة", "Traced " + plan)); en.add(row("Plan", "Traced " + plan)); }
        addCounts(p, "held_pieces", "deactivated_users", "archived_locations", ar, en, "حُجزت", "Held");
        for (JsonNode v : p.path("variants")) {
            String name = v.path("name").asText("");
            ar.add(row(name, String.valueOf(v.path("count").asInt())));
            en.add(row(name, String.valueOf(v.path("count").asInt())));
        }
        int more = p.path("more_variants").asInt(0);
        if (more > 0) { ar.add(row("منتجات أخرى", String.valueOf(more))); en.add(row("Other variants", String.valueOf(more))); }
        return new Rendered(subject, page(subject, test,
                "تم حجز ما يزيد عن حدود باقتك",
                "القطع المحجوزة لا تُباع ولا تُجهز للشحن، والمستخدمون الموقوفون لا يمكنهم تسجيل الدخول. لا يُحذف شيء.",
                "قم بترقية باقتك لاستعادة كل شيء تلقائيًا.", ar,
                "What's over your plan's limits is now held",
                "Held pieces can't be sold or picked, and deactivated users can't sign in. Nothing is deleted.",
                "Upgrade your plan to get everything back automatically.", en,
                "ترقية الباقة", "Upgrade your plan", url));
    }

    /** After an upgrade (payload: plan_code, released_pieces, reactivated_users, unarchived_locations). */
    private static Rendered planRestored(String prefix, JsonNode p, boolean test, String url) {
        String subject = prefix + "عاد كل شيء بعد الترقية / Restored after your upgrade";
        String plan = ReceiptFormat.planName(text(p, "plan_code"));
        List<String[]> ar = new ArrayList<>();
        List<String[]> en = new ArrayList<>();
        if (!plan.isEmpty()) { ar.add(row("الباقة", "Traced " + plan)); en.add(row("Plan", "Traced " + plan)); }
        addCounts(p, "released_pieces", "reactivated_users", "unarchived_locations", ar, en, "عادت", "Restored");
        return new Rendered(subject, page(subject, test,
                "عاد ما كان محجوزًا",
                "باقتك الجديدة تسمح بما كان محجوزًا، فأعدناه.",
                "القطع المستعادة متاحة للبيع، والمستخدمون يمكنهم تسجيل الدخول من جديد.", ar,
                "What was held is back",
                "Your new plan covers what was held, so we brought it back.",
                "Restored pieces can be sold again, and users can sign in again.", en,
                "الفوترة", "Billing", url));
    }

    // ── S8: the free trial ───────────────────────────────────────────────────────

    /** 7 / 3 / 1 days before the trial ends (payload: paid_start_date, last_day — YYYY-MM-DD —, days_left). */
    private static Rendered trialReminder(String prefix, JsonNode p, boolean test, String url) {
        LocalDate from = date(p, "paid_start_date");
        LocalDate last = date(p, "last_day");
        int days = p.path("days_left").asInt(0);
        String subject = prefix + "تجربتك المجانية لباقة Max قربت تخلص / Your free Max trial is ending soon";
        List<String[]> ar = new ArrayList<>();
        List<String[]> en = new ArrayList<>();
        ar.add(row("الباقة", "Traced Max (تجربة مجانية)"));
        en.add(row("Plan", "Traced Max (free trial)"));
        if (last != null) { ar.add(row("آخر يوم في التجربة", ReceiptFormat.dateAr(last))); en.add(row("Last trial day", ReceiptFormat.dateEn(last))); }
        if (days > 0) {
            ar.add(row("الأيام الفاضلة", String.valueOf(days)));
            en.add(row("Days left", String.valueOf(days)));
        }
        String introAr = last == null ? "تجربتك المجانية لباقة Max قربت تخلص."
                : "تجربتك المجانية لباقة Max شغالة لحد آخر يوم " + ReceiptFormat.dateAr(last) + ".";
        String introEn = last == null ? "Your free Max trial is ending soon."
                : "Your free Max trial runs until the end of " + ReceiptFormat.dateEn(last) + ".";
        String nextAr = (from == null ? "بعدها" : "من " + ReceiptFormat.dateAr(from))
                + " هتتحول للباقة المجانية إلا لو اخترت باقة. اختار باقتك من الإعدادات ← الفوترة. مفيش حاجة هتتمسح.";
        String nextEn = (from == null ? "After that" : "From " + ReceiptFormat.dateEn(from))
                + " you'll be on Free unless you choose a plan. Choose one from Settings → Billing. Nothing is deleted.";
        return new Rendered(subject, page(subject, test,
                "تجربتك المجانية قربت تخلص", introAr, nextAr, ar,
                "Your free trial is ending soon", introEn, nextEn, en,
                "اختار باقة", "Choose a plan", url));
    }

    /** The trial ended without a plan (payload: paid_start_date). */
    private static Rendered trialEnded(String prefix, JsonNode p, boolean test, String url) {
        String subject = prefix + "تجربتك المجانية خلصت — حسابك دلوقتي على الباقة المجانية / "
                + "Your trial ended — you're on Free now";
        List<String[]> ar = new ArrayList<>();
        List<String[]> en = new ArrayList<>();
        ar.add(row("الباقة السابقة", "Traced Max (تجربة مجانية)"));
        en.add(row("Previous plan", "Traced Max (free trial)"));
        ar.add(row("الباقة الحالية", "Traced Free"));
        en.add(row("Current plan", "Traced Free"));
        return new Rendered(subject, page(subject, test,
                "تجربتك المجانية خلصت",
                "تجربتك المجانية لباقة Max خلصت، وحسابك دلوقتي على الباقة المجانية.",
                "مفيش حاجة اتمسحت — كل بياناتك ومخزونك زي ما هي. تقدر تختار باقة في أي وقت من الإعدادات ← الفوترة.", ar,
                "Your free trial has ended",
                "Your free Max trial has ended, and your account is now on the Free plan.",
                "Nothing was deleted — your data and stock are all still there. Choose a plan any time from "
                        + "Settings → Billing.", en,
                "اختار باقة", "Choose a plan", url));
    }

    // ── Super admin A5b ───────────────────────────────────────────────────────

    /** A5b — an admin extended (or shortened back) a running trial (payload: paid_start_date, last_day). */
    private static Rendered trialExtended(String prefix, JsonNode p, boolean test, String url) {
        LocalDate first = date(p, "paid_start_date");
        LocalDate last = date(p, "last_day");
        String subject = prefix + "تم تحديث موعد انتهاء تجربتك في Traced / Your Traced trial dates changed";
        List<String[]> ar = new ArrayList<>();
        List<String[]> en = new ArrayList<>();
        if (last != null) {
            ar.add(row("آخر يوم في التجربة", ReceiptFormat.dateAr(last)));
            en.add(row("Last day of your trial", ReceiptFormat.dateEn(last)));
        }
        if (first != null) {
            ar.add(row("تبدأ الباقات المدفوعة في", ReceiptFormat.dateAr(first)));
            en.add(row("Paid plans start on", ReceiptFormat.dateEn(first)));
        }
        String lastAr = last == null ? "" : ReceiptFormat.dateAr(last);
        String lastEn = last == null ? "" : ReceiptFormat.dateEn(last);
        return new Rendered(subject, page(subject, test,
                "تجربتك تنتهي الآن في " + lastAr,
                "تجربتك المجانية لباقة Max مستمرة حتى نهاية يوم " + lastAr + ".",
                "تقدر تختار باقة في أي وقت من الإعدادات ← الفوترة.", ar,
                "Your trial now ends on " + lastEn,
                "Your free Max trial continues until the end of " + lastEn + ".",
                "You can choose a plan any time from Settings → Billing.", en,
                "الفوترة", "Billing", url));
    }

    /** A5b — the next month is complimentary (payload: plan_code, interval, next_charge_at). */
    private static Rendered complimentaryPeriod(String prefix, JsonNode p, boolean test, String url) {
        String plan = ReceiptFormat.planName(text(p, "plan_code"));
        Instant next = instant(p, "next_charge_at");
        LocalDate day = next == null ? null : next.atZone(BillingLaunch.CAIRO).toLocalDate();
        String dayEn = day == null ? "" : ReceiptFormat.dateEn(day);
        String dayAr = day == null ? "" : ReceiptFormat.dateAr(day);
        String subject = prefix + "شهرك القادم علينا / Your next month is on us";
        List<String[]> ar = new ArrayList<>();
        List<String[]> en = new ArrayList<>();
        if (!plan.isEmpty()) {
            ar.add(row("الباقة", "Traced " + plan));
            en.add(row("Plan", "Traced " + plan));
        }
        if (day != null) {
            ar.add(row("الخصم القادم", dayAr));
            en.add(row("Next charge", dayEn));
        }
        return new Rendered(subject, page(subject, test,
                "شهرك القادم علينا",
                "شهرك القادم علينا — باقتك تفضل " + plan + "، والخصم القادم في " + dayAr + ".",
                "لن يتم خصم أي مبلغ عن هذا الشهر.", ar,
                "Your next month is on us",
                "Your next month is on us — your plan stays " + plan + ", next charge " + dayEn + ".",
                "Nothing is charged for that month.", en,
                "الفوترة", "Billing", url));
    }

    /** A5b — an admin undid a scheduled cancel (payload: plan_code, interval, renews_at). */
    private static Rendered cancelUndone(String prefix, JsonNode p, boolean test, String url) {
        String plan = ReceiptFormat.planName(text(p, "plan_code"));
        Instant at = instant(p, "renews_at");
        LocalDate day = at == null ? null : at.atZone(BillingLaunch.CAIRO).toLocalDate();
        String subject = prefix + "اشتراكك في Traced مستمر / Your Traced subscription continues";
        List<String[]> ar = new ArrayList<>();
        List<String[]> en = new ArrayList<>();
        if (!plan.isEmpty()) {
            ar.add(row("الباقة", "Traced " + plan));
            en.add(row("Plan", "Traced " + plan));
        }
        if (day != null) {
            ar.add(row("التجديد القادم", ReceiptFormat.dateAr(day)));
            en.add(row("Next renewal", ReceiptFormat.dateEn(day)));
        }
        return new Rendered(subject, page(subject, test,
                "اشتراكك مستمر",
                "اشتراكك لن ينتهي — سيتم تجديده كالمعتاد.",
                "يمكنك مراجعة اشتراكك من الإعدادات ← الفوترة.", ar,
                "Your subscription continues",
                "Your subscription won't end — it renews as usual.",
                "You can review it from Settings → Billing.", en,
                "الفوترة", "Billing", url));
    }

    /** Free plan gate — a manager / worker asked the owner to pay (payload: requested_by, hide_at). */
    private static Rendered ownerReminder(String prefix, JsonNode p, boolean test, String url) {
        String subject = prefix + "فريقك ينتظرك لمتابعة العمل على Traced / Your team is waiting to use Traced";
        String who = text(p, "requested_by");
        List<String[]> ar = new ArrayList<>();
        List<String[]> en = new ArrayList<>();
        if (!who.isEmpty()) { ar.add(row("طلب التذكير", who)); en.add(row("Asked by", who)); }
        ar.add(row("الباقة الحالية", "Traced Free"));
        en.add(row("Current plan", "Traced Free"));
        return new Rendered(subject, page(subject, test,
                "فريقك ينتظرك",
                "انتقل متجرك إلى الباقة المجانية، ولا يستطيع فريقك استخدام Traced حتى تختار ما تحتفظ به أو تشترك.",
                "أسرع طريقة للعودة: اشترك في باقة بدءًا من 999 جنيهًا شهريًا، وسيعود الجميع إلى العمل فورًا.", ar,
                "Your team is waiting for you",
                "Your store moved to the Free plan, and your team can't use Traced until you choose what to keep — "
                        + "or subscribe.",
                "The fastest way back: subscribe to a plan from EGP 999 / month, and everyone is back right away.", en,
                "اشترك الآن", "Pay now", url));
    }

    private static LocalDate date(JsonNode p, String key) {
        String v = text(p, key);
        if (v.isEmpty()) return null;
        try {
            return LocalDate.parse(v);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static void addCounts(JsonNode p, String pieces, String users, String locations, List<String[]> ar,
                                  List<String[]> en, String verbAr, String verbEn) {
        int np = p.path(pieces).asInt(0), nu = p.path(users).asInt(0), nl = p.path(locations).asInt(0);
        if (np > 0) { ar.add(row("القطع (" + verbAr + ")", String.valueOf(np))); en.add(row("Pieces (" + verbEn.toLowerCase(Locale.ROOT) + ")", String.valueOf(np))); }
        if (nu > 0) { ar.add(row("المستخدمون", String.valueOf(nu))); en.add(row("Users", String.valueOf(nu))); }
        if (nl > 0) { ar.add(row("المواقع", String.valueOf(nl))); en.add(row("Locations", String.valueOf(nl))); }
    }

    // ── downgrade wording ──────────────────────────────────────────────────────

    static boolean tonight(Instant at, Instant now) {
        return !at.isBefore(now) && Duration.between(now, at).compareTo(Duration.ofHours(24)) <= 0;
    }

    public static String downgradeEn(Instant at, Instant now) {
        String day = EN_DAY.format(at.atZone(BillingLaunch.CAIRO));
        return tonight(at, now) ? "tonight at 3:00 AM (Cairo time), " + day : "at 3:00 AM (Cairo time) on " + day;
    }

    public static String downgradeAr(Instant at, Instant now) {
        String day = AR_DAY.format(at.atZone(BillingLaunch.CAIRO));
        return tonight(at, now) ? "الليلة الساعة 3 الفجر (بتوقيت القاهرة)، " + day : "الساعة 3 الفجر (بتوقيت القاهرة) يوم " + day;
    }

    // ── layout ──────────────────────────────────────────────────────────────────

    private static String page(String subject, boolean test, String titleAr, String introAr, String nextAr,
                               List<String[]> rowsAr, String titleEn, String introEn, String nextEn,
                               List<String[]> rowsEn, String buttonAr, String buttonEn, String url) {
        StringBuilder h = new StringBuilder(6_000);
        h.append("<!DOCTYPE html>\n<html lang=\"ar\">\n<head>\n<meta http-equiv=\"Content-Type\" content=\"text/html; charset=UTF-8\" />\n")
         .append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\" />\n")
         .append("<title>").append(esc(subject)).append("</title>\n</head>\n")
         .append("<body style=\"margin:0; padding:0; background-color:#F4F5F7;\">\n")
         .append("<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\" style=\"background-color:#F4F5F7;\"><tr>")
         .append("<td align=\"center\" style=\"padding:32px 16px;\">\n")
         .append("<table role=\"presentation\" width=\"600\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\" style=\"width:600px; max-width:600px;\">\n")
         .append("<tr><td align=\"left\" style=\"padding:0 0 16px 4px; font-family:").append(FONT)
         .append("; font-size:20px; font-weight:bold; color:#1F2937;\">traced</td></tr>\n");
        if (test) {
            h.append("<tr><td style=\"padding:0 0 12px 0;\"><div style=\"background-color:#FEF3C7; border:1px solid #F59E0B; ")
             .append("border-radius:8px; padding:10px 16px; font-family:").append(FONT)
             .append("; font-size:14px; color:#92400E; text-align:center;\">")
             .append("[TEST] وضع تجريبي · [TEST] Test mode</div></td></tr>\n");
        }
        h.append("<tr><td style=\"background-color:#FFFFFF; border:1px solid #E5E7EB; border-radius:12px;\">\n");
        section(h, "rtl", "right", FONT_AR, titleAr, introAr, nextAr, rowsAr, buttonAr, url);
        h.append("<tr><td style=\"padding:0 40px;\"><div style=\"border-top:1px solid #E5E7EB; height:1px; line-height:1px;\">&nbsp;</div></td></tr>\n");
        section(h, "ltr", "left", FONT, titleEn, introEn, nextEn, rowsEn, buttonEn, url);
        h.append("</td></tr>\n</table>\n</td></tr></table>\n</body>\n</html>\n");
        return h.toString();
    }

    private static void section(StringBuilder h, String dir, String align, String font, String title, String intro,
                                String next, List<String[]> rows, String button, String url) {
        h.append("<table role=\"presentation\" dir=\"").append(dir)
         .append("\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\">\n");
        h.append("<tr><td align=\"").append(align).append("\" style=\"padding:32px 40px 0 40px; font-family:").append(font)
         .append("; font-size:22px; line-height:30px; font-weight:bold; color:#1F2937;\">").append(esc(title)).append("</td></tr>\n");
        h.append("<tr><td align=\"").append(align).append("\" style=\"padding:8px 40px 0 40px; font-family:").append(font)
         .append("; font-size:16px; line-height:26px; color:#4B5563;\">").append(esc(intro)).append("</td></tr>\n");
        h.append("<tr><td style=\"padding:16px 40px 0 40px;\"><table role=\"presentation\" dir=\"").append(dir)
         .append("\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\">\n");
        for (String[] row : rows) {
            h.append("<tr><td align=\"").append(align).append("\" style=\"padding:6px 0; font-family:").append(font)
             .append("; font-size:14px; color:#6B7280; width:40%;\">").append(esc(row[0]))
             .append("</td><td align=\"").append(align).append("\" style=\"padding:6px 0; font-family:").append(font)
             .append("; font-size:14px; color:#1F2937;\" dir=\"auto\">").append(esc(row[1])).append("</td></tr>\n");
        }
        h.append("</table></td></tr>\n");
        if (next != null && !next.isBlank()) {
            h.append("<tr><td align=\"").append(align).append("\" style=\"padding:16px 40px 0 40px; font-family:").append(font)
             .append("; font-size:16px; line-height:26px; font-weight:bold; color:#1F2937;\">").append(esc(next)).append("</td></tr>\n");
        }
        if (button != null && url != null && url.startsWith("http")) {
            h.append("<tr><td align=\"").append(align).append("\" style=\"padding:20px 40px 0 40px;\"><a href=\"")
             .append(esc(url)).append("\" style=\"display:inline-block; background-color:#1F2937; color:#FFFFFF; ")
             .append("font-family:").append(font).append("; font-size:15px; font-weight:bold; text-decoration:none; ")
             .append("padding:12px 24px; border-radius:8px;\">").append(esc(button)).append("</a></td></tr>\n");
        }
        h.append("<tr><td style=\"padding:0 0 32px 0;\">&nbsp;</td></tr>\n</table>\n");
    }

    private static String[] row(String k, String v) {
        return new String[]{k, v};
    }

    private static String card(JsonNode p, String fallback) {
        String brand = text(p, "card_brand");
        String last4 = text(p, "card_last4");
        if (brand.isEmpty() && last4.isEmpty()) return null;
        return (brand.isEmpty() ? fallback : brand) + (last4.isEmpty() ? "" : " •••• " + last4);
    }

    private static String text(JsonNode p, String key) {
        JsonNode n = p.path(key);
        return n.isTextual() ? n.asText() : "";
    }

    private static Instant instant(JsonNode p, String key) {
        String s = text(p, key);
        if (s.isEmpty()) return null;
        try {
            return Instant.parse(s);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String esc(String s) {
        return BillingReceiptEmail.esc(s);
    }
}
