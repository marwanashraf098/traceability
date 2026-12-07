package com.traceability.admin.billing;

import com.traceability.admin.billing.BillingFixtures.C;
import com.traceability.admin.billing.BillingFixtures.S;
import com.traceability.admin.platform.HealthRules;
import com.traceability.billing.recovery.BillingDowngrade;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static com.traceability.admin.billing.BillingHealthRules.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Super admin A5a — the billing founder-alert rules, pure. Each rule fires on its condition and resolves (no firing)
 * when it clears; a tenant with no / stale facts is unknown for the billing rules only; platform rules are unknown only
 * while not firing.
 *
 * <p>Revert checks (2026-12-07, each red, then restored): renewal grace 2 h → 0 (r2 "1 h after due" fires); the
 * downgrade grace removed (d1 "1 min after" fires); spike {@code >} → {@code >=} (s1 "3 is not a spike" fires);
 * the silent-webhook clause removed (w2 red); unknown tenants dropped from unknownKeys (u1 red).
 */
class BillingHealthRulesTest {

    static final Instant NOW = Instant.parse("2026-12-15T12:00:00Z"); // 14:00 Cairo
    static final AdminBillingSettings LIVE = BillingFixtures.settings("live");

    static List<String> rules(HealthRules.Evaluation ev) {
        return ev.firings().stream().map(HealthRules.Firing::ruleKey).toList();
    }

    static HealthRules.Evaluation one(C c) {
        return evaluate(List.of(new Input(UUID.randomUUID(), "M", c.build())), LIVE, NOW);
    }

    @Test
    void r1_renewalDueAt_dailyRunAndScheduledChange() {
        // Period ends 08:00Z = 10:00 Cairo on 15 Dec → due 10:00 Cairo that day.
        assertThat(renewalDueAt(new S().end(Instant.parse("2026-12-15T08:00:00Z")).build()))
                .isEqualTo(Instant.parse("2026-12-15T08:00:00Z"));
        // Ends 23:30Z on 15 Dec = 01:30 Cairo on 16 Dec → the 16th's 10:00 Cairo run.
        assertThat(renewalDueAt(new S().end(Instant.parse("2026-12-15T23:30:00Z")).build()))
                .isEqualTo(Instant.parse("2026-12-16T08:00:00Z"));
        // A scheduled change: the first :20 UTC at/after the period end.
        assertThat(renewalDueAt(new S().scheduled("pro", "month").end(Instant.parse("2026-12-15T12:25:00Z")).build()))
                .isEqualTo(Instant.parse("2026-12-15T13:20:00Z"));
        assertThat(renewalDueAt(new S().scheduled("pro", "month").end(Instant.parse("2026-12-15T12:10:00Z")).build()))
                .isEqualTo(Instant.parse("2026-12-15T12:20:00Z"));
    }

    @Test
    void r3_renewalsInDryRun_ruleNotChecked_infoLine_neverUnknown() {
        AdminBillingSettings dry = BillingFixtures.settings("live", true);
        S due4hAgo = new S().end(Instant.parse("2026-12-15T08:00:00Z"));
        Input overdue = new Input(UUID.randomUUID(), "M", new C().sub(due4hAgo).build());
        // Dry run on: no firing, an info line, and the rule is not "unknown" for a merchant with no facts (so an alert
        // left open from before the switch clears).
        UUID noFacts = UUID.randomUUID();
        HealthRules.Evaluation ev = evaluate(List.of(overdue, new Input(noFacts, "N", null)), dry, NOW);
        assertThat(rules(ev)).isEmpty();
        assertThat(ev.unknownKeys()).doesNotContain(key(RENEWAL_NOT_ATTEMPTED, noFacts))
                .contains(key(CHARGE_STUCK, noFacts));
        assertThat(info(dry)).containsExactly("Renewals in dry run — not charging");
        assertThat(renewalOverdue(overdue.core(), dry, NOW)).isFalse();     // the Subscriptions row flag too
        // Dry run off: the same merchant fires, no info line.
        assertThat(rules(evaluate(List.of(overdue), LIVE, NOW))).containsExactly(RENEWAL_NOT_ATTEMPTED);
        assertThat(info(LIVE)).isEmpty();
        assertThat(renewalOverdue(overdue.core(), LIVE, NOW)).isTrue();
    }

    @Test
    void r4_renewalsOff_likeDryRun_offWinsTheInfoLine() {
        Input overdue = new Input(UUID.randomUUID(), "M", new C().sub(new S().end(Instant.parse("2026-12-15T08:00:00Z"))).build());
        for (boolean dryRun : new boolean[] {false, true}) {
            AdminBillingSettings off = BillingFixtures.settings("live", false, dryRun);
            assertThat(rules(evaluate(List.of(overdue), off, NOW))).as("dryRun=" + dryRun).isEmpty();
            assertThat(renewalOverdue(overdue.core(), off, NOW)).isFalse();
            assertThat(info(off)).containsExactly("Renewals off — not charging");
        }
        // Enabled and charging: fires.
        assertThat(rules(evaluate(List.of(overdue), BillingFixtures.settings("live", true, false), NOW)))
                .containsExactly(RENEWAL_NOT_ATTEMPTED);
    }

    @Test
    void c2_cardCheckStuck_ownLabel_neverAChargeOrSpike() {
        Instant opened = NOW.minus(Duration.ofMinutes(45));
        HealthRules.Evaluation ev = one(new C().cardChecksStuck(1, opened));
        assertThat(rules(ev)).containsExactly(CARD_CHECK_STUCK);
        HealthRules.Firing f = ev.firings().get(0);
        assertThat(f.summary()).isEqualTo("Card check stuck");
        assertThat(f.numbers()).containsEntry("card_checks", 1L).containsEntry("oldest_minutes", 45L);
        assertThat(TITLES.get(CARD_CHECK_STUCK)).isEqualTo("Card check stuck");
        assertThat(TENANT_RULES).contains(CARD_CHECK_STUCK);
        // Resolves when it has an outcome; a charge stuck is still its own rule.
        assertThat(rules(one(new C()))).isEmpty();
        assertThat(rules(one(new C().stuck(0, 0, 1, opened).cardChecksStuck(1, opened))))
                .containsExactlyInAnyOrder(CHARGE_STUCK, CARD_CHECK_STUCK);
        // Unknown core → the card-check key is unknown too (never resolved on missing facts).
        UUID id = UUID.randomUUID();
        assertThat(evaluate(List.of(new Input(id, "N", null)), LIVE, NOW).unknownKeys()).contains(key(CARD_CHECK_STUCK, id));
    }

    @Test
    void r2_renewalNotAttempted_firesAfterGrace_resolvesWhenAttempted() {
        S due3hAgo = new S().end(Instant.parse("2026-12-15T08:00:00Z")); // due 08:00Z, now 12:00Z → 4 h
        assertThat(rules(one(new C().sub(due3hAgo)))).containsExactly(RENEWAL_NOT_ATTEMPTED);
        assertThat(rules(one(new C().sub(due3hAgo).renewalAttempted()))).isEmpty();
        // 1 h after due: inside the grace.
        assertThat(rules(evaluate(List.of(new Input(UUID.randomUUID(), "M", new C().sub(due3hAgo).build())), LIVE,
                Instant.parse("2026-12-15T09:00:00Z")))).isEmpty();
        // Not renewable: cancelling, trial, another Kashier mode, past due.
        assertThat(rules(one(new C().sub(new S().end(Instant.parse("2026-12-15T08:00:00Z")).cancelAtEnd())))).isEmpty();
        assertThat(rules(one(new C().sub(new S().state("trialing").end(Instant.parse("2026-12-15T08:00:00Z")))))).isEmpty();
        assertThat(rules(one(new C().sub(new S().mode("test").end(Instant.parse("2026-12-15T08:00:00Z")))))).isEmpty();
        // The numbers carry the job's own skip reason and the switch.
        HealthRules.Firing f = one(new C().sub(due3hAgo).skip("no_card")).firings().get(0);
        assertThat(f.numbers()).containsEntry("skip_reason", "no_card").containsEntry("renewals", "on");
    }

    @Test
    void d1_downgradeOverdue_afterTheRunPlusGrace() {
        Instant since = Instant.parse("2026-12-14T10:00:00Z");
        Instant at = BillingDowngrade.downgradeAt(since, Duration.ofHours(6)); // 03:00 Cairo on the 15th
        assertThat(at).isEqualTo(Instant.parse("2026-12-15T01:00:00Z"));
        C pastDue = new C().sub(new S().pastDue(since));
        assertThat(rules(evaluate(List.of(new Input(UUID.randomUUID(), "M", pastDue.build())), LIVE,
                at.plus(DOWNGRADE_GRACE).plusSeconds(60)))).containsExactly(DOWNGRADE_OVERDUE);
        assertThat(rules(evaluate(List.of(new Input(UUID.randomUUID(), "M", pastDue.build())), LIVE,
                at.plusSeconds(60)))).isEmpty();
        // Moved to Free → resolved.
        assertThat(rules(one(new C().sub(new S().state("free").downgraded(at))))).isEmpty();
        HealthRules.Firing f = one(new C().sub(new S().pastDue(since)).held("needs_review")).firings().get(0);
        assertThat(f.numbers()).containsEntry("held_reason", "needs_review").containsEntry("downgrade", "on");
    }

    @Test
    void c1_chargeStuck_planHold_notice_fireAndClear() {
        assertThat(rules(one(new C().stuck(1, 0, 0, NOW.minusSeconds(3600))))).containsExactly(CHARGE_STUCK);
        assertThat(rules(one(new C().stuck(0, 1, 0, NOW.minusSeconds(3600))))).containsExactly(CHARGE_STUCK);
        assertThat(rules(one(new C().stuck(0, 0, 1, NOW.minusSeconds(3600))))).containsExactly(CHARGE_STUCK);
        assertThat(rules(one(new C().holdProblems(2)))).containsExactly(PLAN_HOLD_SYNC);
        assertThat(rules(one(new C().noticesFailed(1, "trial_reminder")))).containsExactly(NOTICE_FAILED);
        assertThat(rules(one(new C().receiptsFailed(1)))).containsExactly(NOTICE_FAILED);
        assertThat(one(new C().noticesFailed(2, "payment_failed", "trial_reminder")).firings().get(0).numbers())
                .containsEntry("kinds", "payment_failed, trial_reminder");
        assertThat(rules(one(new C()))).isEmpty();
    }

    @Test
    void w1_webhookReadBackProblems_platform() {
        assertThat(rules(one(new C().webhooks(5, 1, 0)))).containsExactly(WEBHOOK_PROBLEM);
        assertThat(rules(one(new C().webhooks(5, 0, 1)))).containsExactly(WEBHOOK_PROBLEM);
        HealthRules.Firing f = one(new C().webhooks(5, 1, 0)).firings().get(0);
        assertThat(f.tenantId()).isNull();
    }

    @Test
    void w2_noWebhookFor24h_whileChargesReachedKashier() {
        assertThat(rules(one(new C().reached(2)))).containsExactly(WEBHOOK_PROBLEM);
        assertThat(rules(one(new C().reached(2).webhooks(3, 0, 0)))).isEmpty();
        assertThat(rules(one(new C()))).isEmpty(); // nothing charged, nothing received: quiet, not a problem
    }

    @Test
    void s1_failedChargesSpike_moreThan3InAnHour_acrossMerchants() {
        Input a = new Input(UUID.randomUUID(), "A", new C().failed(3, 2).build());
        Input b = new Input(UUID.randomUUID(), "B", new C().failed(2, 2).build());
        assertThat(rules(evaluate(List.of(a, b), LIVE, NOW))).containsExactly(FAILED_SPIKE);
        Input c = new Input(UUID.randomUUID(), "C", new C().failed(3, 1).build());
        assertThat(rules(evaluate(List.of(a, c), LIVE, NOW))).isEmpty(); // 3 is not a spike
    }

    @Test
    void u1_unknownTenant_billingRulesOnly_platformUnknownUnlessFiring() {
        UUID unknown = UUID.randomUUID();
        HealthRules.Evaluation ev = evaluate(List.of(new Input(unknown, "U", null),
                new Input(UUID.randomUUID(), "K", new C().build())), LIVE, NOW);
        assertThat(ev.firings()).isEmpty();
        assertThat(ev.unknownTenants()).isEmpty(); // never the whole tenant (its A3 alerts stay decidable)
        for (String r : TENANT_RULES) assertThat(ev.unknownKeys()).contains(key(r, unknown));
        assertThat(ev.unknownPlatformRules()).containsExactlyInAnyOrder(WEBHOOK_PROBLEM, FAILED_SPIKE);

        HealthRules.Evaluation firing = evaluate(List.of(new Input(unknown, "U", null),
                new Input(UUID.randomUUID(), "K", new C().failed(9, 9).build())), LIVE, NOW);
        assertThat(rules(firing)).containsExactly(FAILED_SPIKE);
        assertThat(firing.unknownPlatformRules()).containsExactly(WEBHOOK_PROBLEM);
    }

    @Test
    void l1_tileLevel() {
        List<Input> ok = List.of(new Input(UUID.randomUUID(), "K", new C().build()));
        assertThat(level(evaluate(ok, LIVE, NOW), ok)).isEqualTo(HealthRules.Level.GREEN);
        List<Input> watch = List.of(new Input(UUID.randomUUID(), "K", new C().failed(1, 0).build()));
        assertThat(level(evaluate(watch, LIVE, NOW), watch)).isEqualTo(HealthRules.Level.AMBER);
        List<Input> red = List.of(new Input(UUID.randomUUID(), "K", new C().holdProblems(1).build()));
        assertThat(level(evaluate(red, LIVE, NOW), red)).isEqualTo(HealthRules.Level.RED);
        List<Input> none = List.of(new Input(UUID.randomUUID(), "K", null));
        assertThat(level(evaluate(none, LIVE, NOW), none)).isEqualTo(HealthRules.Level.GREY);
    }

    @Test
    void e1_evaluationPlus_keepsBothSidesUnknowns() {
        HealthRules.Evaluation a = new HealthRules.Evaluation(List.of(), List.of("failed_jobs"), List.of(UUID.randomUUID()));
        HealthRules.Evaluation b = one(new C().holdProblems(1));
        HealthRules.Evaluation both = a.plus(b);
        assertThat(both.unknownPlatformRules()).containsExactly("failed_jobs");
        assertThat(both.unknownTenants()).hasSize(1);
        assertThat(rules(both)).containsExactly(PLAN_HOLD_SYNC);
    }
}
