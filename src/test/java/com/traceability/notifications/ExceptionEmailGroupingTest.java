package com.traceability.notifications;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Alert email flood (ClickUp 123ru7v460r): a mass event of one alert type is ONE summary row with
 * a count and a link, not one row per item; small groups are listed item by item as before.
 * Pure formatter test — no database.
 */
class ExceptionEmailGroupingTest {

    private static final String ARABIC_MARKER = "<!-- ============ ARABIC ============ -->";

    private static Map<String, Object> item(String type, String severity, String key) {
        return Map.of("type", type, "severity", severity, "subject_key", key,
                "descriptionEn", "Bosta delivery " + key + " is not linked",
                "descriptionAr", "شحنة بوسطة " + key + " غير مربوطة");
    }

    private static List<Map<String, Object>> many(String type, String severity, int n) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (int i = 1; i <= n; i++) out.add(item(type, severity, "TN" + i));
        return out;
    }

    private static int count(String haystack, String needle) {
        int n = 0, i = 0;
        while ((i = haystack.indexOf(needle, i)) >= 0) { n++; i += needle.length(); }
        return n;
    }

    private static String en(String body) { return body.substring(0, body.indexOf(ARABIC_MARKER)); }
    private static String ar(String body) { return body.substring(body.indexOf(ARABIC_MARKER)); }

    @Test
    void g1_massEventOfOneType_oneSummaryRow_withCountAndLink() {
        String body = ExceptionEmailFormatter.buildAlertBody(
                many("unlinked_bosta_delivery", "HIGH", 153), "https://app.tracedtech.com/");

        // one row per language, not 153
        assertThat(count(en(body), "border-radius:6px")).isEqualTo(1);
        assertThat(count(ar(body), "border-radius:6px")).isEqualTo(1);
        // the email still says how many items it covers
        assertThat(body).contains("153 exceptions need your attention");
        assertThat(en(body)).contains("TN1 is not linked").doesNotContain("TN2 is not linked")
                .contains("And 152 more like this.").contains("See all 153 in Traced");
        assertThat(ar(body)).contains("و152 أخرى مثلها.").contains("شاهد الـ153 كلها في Traced");
        assertThat(body).contains("href=\"https://app.tracedtech.com/exceptions?type=unlinked_bosta_delivery\"");
        assertThat(body).doesNotContain("{{");
    }

    @Test
    void g2_smallGroups_listedItemByItem_unchanged() {
        List<Map<String, Object>> items = new ArrayList<>(many("a_type", "HIGH", ExceptionEmailFormatter.GROUP_THRESHOLD));
        items.add(item("b_type", "CRITICAL", "X"));
        String body = ExceptionEmailFormatter.buildAlertBody(items, "https://app.tracedtech.com");

        assertThat(count(en(body), "border-radius:6px")).isEqualTo(ExceptionEmailFormatter.GROUP_THRESHOLD + 1);
        assertThat(body).doesNotContain("more like this").doesNotContain("/exceptions?type=");
    }

    @Test
    void g3_mixed_bigTypeGrouped_otherTypesStillListed_typesInFirstSeenOrder() {
        List<Map<String, Object>> items = new ArrayList<>();
        items.add(item("small", "CRITICAL", "S1"));
        items.addAll(many("big", "HIGH", 40));
        items.add(item("small", "CRITICAL", "S2"));
        String body = ExceptionEmailFormatter.buildAlertBody(items, "https://app.tracedtech.com");
        String en = en(body);

        assertThat(count(en, "border-radius:6px")).isEqualTo(3);        // S1, S2, the big group
        // types appear in order of their first item; items of one type stay together
        assertThat(en.indexOf("S1 is not linked")).isLessThan(en.indexOf("S2 is not linked"));
        assertThat(en.indexOf("S2 is not linked")).isLessThan(en.indexOf("And 39 more"));
        assertThat(body).contains("42 exceptions need your attention");
    }

    @Test
    void g4_groupTakesTheHighestSeverity() {
        List<Map<String, Object>> items = new ArrayList<>(many("mixed", "HIGH", 8));
        items.add(item("mixed", "CRITICAL", "C"));
        String en = en(ExceptionEmailFormatter.buildAlertBody(items, null));
        assertThat(en).contains("#DC2626").contains("CRITICAL").doesNotContain("#D97706");
    }

    @Test
    void g5_noAppUrl_noLink_plainWords() {
        String body = ExceptionEmailFormatter.buildAlertBody(many("t", "HIGH", 9), null);
        assertThat(body).doesNotContain("<a href=\"http").contains("Open Alerts in Traced to see them all.")
                .contains("افتح التنبيهات في Traced لتراها كلها.");
        assertThat(ExceptionEmailFormatter.alertsLink("javascript:alert(1)", "t")).isNull();
        assertThat(ExceptionEmailFormatter.alertsLink("https://x.test", "a b&c")).isEqualTo("https://x.test/exceptions?type=a+b%26c");
    }

    @Test
    void g6_digestGroupsTheSameWay() {
        String body = ExceptionEmailFormatter.buildDigestBody(many("unlinked", "MEDIUM", 60), 60, 0, 60, "11 Dec 2026");
        assertThat(count(en(body), "border-radius:6px")).isEqualTo(1);
        assertThat(en(body)).contains("And 59 more like this.");
        assertThat(body).doesNotContain("{{");
    }

    @Test
    void g7_descriptionStillEscaped_inGroupedRow() {
        List<Map<String, Object>> items = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            items.add(Map.of("type", "t", "severity", "HIGH", "subject_key", "k" + i,
                    "descriptionEn", "<script>x</script>", "descriptionAr", "<b>y</b>"));
        }
        String body = ExceptionEmailFormatter.buildAlertBody(items, "https://app.tracedtech.com");
        assertThat(body).doesNotContain("<script>").contains("&lt;script&gt;").doesNotContain("<b>y</b>");
    }
}
