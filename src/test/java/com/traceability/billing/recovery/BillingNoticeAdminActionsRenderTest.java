package com.traceability.billing.recovery;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Super admin A5b — the merchant notices an admin action queues: the free month ("Your next month is on us — your plan
 * stays <plan>, next charge <date>"), the trial's new dates, "subscription continues", and the NEUTRAL wording of an
 * admin cancel / downgrade (when it happens — never "you cancelled").
 */
class BillingNoticeAdminActionsRenderTest {

    static final ObjectMapper M = new ObjectMapper();
    static final String URL = "https://app.example.test/settings?tab=billing";

    static BillingNoticeEmail.Rendered render(String kind, ObjectNode p) {
        return BillingNoticeEmail.render(kind, p, false, Instant.parse("2026-12-12T10:00:00Z"), URL);
    }

    @Test
    void n1_complimentaryPeriod_theApprovedSentence() {
        ObjectNode p = M.createObjectNode();
        p.put("plan_code", "pro");
        p.put("interval", "month");
        p.put("next_charge_at", "2027-02-14T08:00:00Z");
        BillingNoticeEmail.Rendered m = render("complimentary_period", p);
        assertThat(m.subject()).contains("Your next month is on us");
        assertThat(m.html()).contains("Your next month is on us — your plan stays Pro, next charge")
                .contains("Nothing is charged for that month.");
    }

    @Test
    void n2_trialExtended_lastDay() {
        ObjectNode p = M.createObjectNode();
        p.put("paid_start_date", "2027-01-05");
        p.put("last_day", "2027-01-04");
        BillingNoticeEmail.Rendered m = render("trial_extended", p);
        assertThat(m.subject()).contains("Your Traced trial dates changed");
        assertThat(m.html()).contains("Your trial now ends on").contains("Paid plans start on");
    }

    @Test
    void n3_adminCancel_neutral_ownerCancel_unchanged() {
        ObjectNode p = M.createObjectNode();
        p.put("plan_code", "pro");
        p.put("effective_at", "2027-01-10T08:00:00Z");
        p.put("source", "admin");
        String admin = render("cancel_scheduled", p).html();
        assertThat(admin).contains("Your subscription will end on").doesNotContain("was cancelled");
        p.remove("source");
        assertThat(render("cancel_scheduled", p).html()).contains("Your subscription was cancelled");
    }

    @Test
    void n4_adminDowngrade_neutral_andCancelUndone() {
        ObjectNode p = M.createObjectNode();
        p.put("from_plan_code", "pro");
        p.put("plan_code", "plus");
        p.put("interval", "month");
        p.put("effective_at", "2027-01-10T08:00:00Z");
        p.put("source", "admin");
        assertThat(render("downgrade_scheduled", p).html()).contains("Your plan will change on");
        ObjectNode u = M.createObjectNode();
        u.put("plan_code", "pro");
        u.put("interval", "month");
        u.put("renews_at", "2027-01-10T08:00:00Z");
        assertThat(render("cancel_undone", u).html()).contains("it renews as usual.");
    }

    @Test
    void n5_everyNewKindIsAKnownNotice() {
        assertThat(BillingNotices.KINDS).contains("trial_extended", "complimentary_period", "cancel_undone");
        assertThat(BillingNotices.TRIAL_KINDS).contains("trial_extended");
    }
}
