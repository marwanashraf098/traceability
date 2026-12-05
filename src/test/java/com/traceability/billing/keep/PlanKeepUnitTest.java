package com.traceability.billing.keep;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.traceability.billing.recovery.BillingNoticeEmail;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Kashier S7b — reminder timing ({@link PlanKeepJob#which}: from the lead days before the boundary, and on its Cairo
 * day; nothing after it) and the three new owner emails (bilingual, Arabic first, [TEST] in test mode, counts shown,
 * no identifiers beyond what the payload carries).
 */
class PlanKeepUnitTest {

    private static final ObjectMapper M = new ObjectMapper();
    // 2026-12-20 03:00 Cairo (01:00 UTC) — a boundary.
    private static final Instant AT = Instant.parse("2026-12-20T01:00:00Z");

    @Test
    void u1_which_leadDays_dayOf_never_after() {
        assertThat(PlanKeepJob.which(AT.minusSeconds(4 * 86400), AT, 3)).isNull();
        assertThat(PlanKeepJob.which(AT.minusSeconds(3 * 86400), AT, 3)).isEqualTo("before");
        assertThat(PlanKeepJob.which(AT.minusSeconds(2 * 86400), AT, 3)).isEqualTo("before");
        // 2026-12-19 22:30 UTC = 2026-12-20 00:30 Cairo → the boundary's day
        assertThat(PlanKeepJob.which(Instant.parse("2026-12-19T22:30:00Z"), AT, 3)).isEqualTo("day");
        assertThat(PlanKeepJob.which(AT, AT, 3)).isNull();
        assertThat(PlanKeepJob.which(AT.plusSeconds(60), AT, 3)).isNull();
        // yearly: 7 days ahead
        assertThat(PlanKeepJob.which(AT.minusSeconds(7 * 86400), AT, 7)).isEqualTo("before");
        assertThat(PlanKeepJob.which(AT.minusSeconds(8 * 86400), AT, 7)).isNull();
    }

    @Test
    void u2_keepReminder_bilingual_arabicFirst_countsAndDate() {
        ObjectNode p = M.createObjectNode().put("plan_code", "free").put("at", AT.toString())
            .put("hold_pieces", 10).put("deactivate_users", 1).put("archive_locations", 0);
        BillingNoticeEmail.Rendered r = BillingNoticeEmail.render("keep_reminder", p, false, AT.minusSeconds(86400),
            "https://app.example/settings?tab=billing");
        assertThat(r.subject()).contains("Choose what to keep").contains("اختر ما تحتفظ به").doesNotContain("[TEST]");
        assertThat(r.html().indexOf("باقتك الجديدة")).isLessThan(r.html().indexOf("Your new plan"));
        assertThat(r.html()).contains("20 December 2026").contains("10").contains("https://app.example/settings?tab=billing");
    }

    @Test
    void u3_piecesHeld_and_planRestored_render_testPrefix() {
        ObjectNode held = M.createObjectNode().put("plan_code", "free").put("held_pieces", 13);
        held.putArray("variants").addObject().put("name", "Shirt / M").put("count", 13);
        BillingNoticeEmail.Rendered h = BillingNoticeEmail.render("pieces_held", held, true, AT, "https://x/b");
        assertThat(h.subject()).startsWith("[TEST]").contains("Some stock is held by your plan");
        assertThat(h.html()).contains("Shirt / M").contains("13").contains("Upgrade your plan");

        ObjectNode back = M.createObjectNode().put("plan_code", "pro").put("released_pieces", 4).put("reactivated_users", 2);
        BillingNoticeEmail.Rendered b = BillingNoticeEmail.render("plan_restored", back, false, AT, "https://x/b");
        assertThat(b.subject()).contains("Restored after your upgrade").doesNotContain("[TEST]");
        assertThat(b.html()).contains("What was held is back").contains("4").contains("2");
    }
}
