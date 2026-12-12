package com.traceability.admin.actions;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Super admin A5b — a billing run's founder e-mail: outcome + refusal code + before → after of the allow-listed
 * subscription fields only; a value that doesn't look like a code / date / number (a name, an e-mail, a card number)
 * is dropped, and keys outside the allow-list never appear.
 */
class ActionNoticesBillingLinesTest {

    @Test
    void b1_beforeAfter_codesAndDatesOnly() {
        Map<String, Object> before = new LinkedHashMap<>();
        before.put("state", "trialing");
        before.put("trialEndsAt", "2026-12-26T22:00:00Z");
        before.put("trialExtensionDays", 0);
        before.put("planCode", "Acme Stores");             // not a code → dropped
        Map<String, Object> after = new LinkedHashMap<>(before);
        after.put("trialEndsAt", "2027-01-02T22:00:00Z");
        after.put("trialExtensionDays", 7);
        after.put("ownerEmail", "owner@merchant.test");     // not allow-listed → never shown
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("outcome", "trial_extended");
        result.put("before", before);
        result.put("after", after);
        ActionNotices.Mail m = ActionNotices.mail("trial_extend", "done", UUID.randomUUID(), UUID.randomUUID(), null, result);
        String all = String.join("\n", m.lines()) + m.subject();
        assertThat(all).contains("Outcome: trial_extended")
                .contains("trialEndsAt: 2026-12-26T22:00:00Z → 2027-01-02T22:00:00Z")
                .contains("trialExtensionDays: 0 → 7")
                .contains("state: trialing")
                .doesNotContain("Acme").doesNotContain("@merchant.test").doesNotContain("ownerEmail");
    }

    @Test
    void b2_refusedRun_showsTheCode() {
        Map<String, Object> result = Map.of("refusal", Map.of("code", "TRIAL_ENDED", "message", "Acme's trial ended"));
        ActionNotices.Mail m = ActionNotices.mail("trial_extend", "failed", UUID.randomUUID(), UUID.randomUUID(),
                "A5B_REFUSED:TRIAL_ENDED", result);
        assertThat(String.join("\n", m.lines())).contains("Refused: TRIAL_ENDED").doesNotContain("Acme");
    }
}
