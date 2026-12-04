package com.traceability.billing.plan;

import com.traceability.billing.plan.PlanChangeRules.Days;
import com.traceability.billing.plan.PlanChangeRules.Kind;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Kashier S7a — the plan-change rules, pure. The four worked examples are the ones approved with the design
 * (2026-12-03): Plus → Pro monthly 21/31 → 135 EGP; Pro → Max monthly 16/30 → 693 EGP; Plus → Pro yearly 200/365 →
 * 1,095 EGP; Plus monthly → Plus yearly 21/31 → 9,313 EGP.
 */
class PlanChangeRulesTest {

    @Test
    void c1_classify() {
        assertThat(PlanChangeRules.classify("plus", "month", "pro", "month")).isEqualTo(Kind.UPGRADE);
        assertThat(PlanChangeRules.classify("plus", "year", "max", "year")).isEqualTo(Kind.UPGRADE);     // Q1: yearly up = now
        assertThat(PlanChangeRules.classify("plus", "month", "plus", "year")).isEqualTo(Kind.INTERVAL_UPGRADE);
        assertThat(PlanChangeRules.classify("plus", "month", "max", "year")).isEqualTo(Kind.INTERVAL_UPGRADE);
        assertThat(PlanChangeRules.classify("pro", "month", "plus", "month")).isEqualTo(Kind.SCHEDULED);
        assertThat(PlanChangeRules.classify("pro", "year", "pro", "month")).isEqualTo(Kind.SCHEDULED);  // yearly → monthly waits
        assertThat(PlanChangeRules.classify("max", "year", "pro", "month")).isEqualTo(Kind.SCHEDULED);
        assertThat(PlanChangeRules.classify("pro", "month", "plus", "year")).isEqualTo(Kind.SCHEDULED); // lower plan waits
        assertThat(PlanChangeRules.classify("pro", "month", "free", "month")).isEqualTo(Kind.CANCEL);
        assertThat(PlanChangeRules.classify("pro", "month", "pro", "month")).isEqualTo(Kind.NONE);
    }

    @Test
    void p1_plusToPro_monthly_21of31_is135() {
        Days d = new Days(21, 31);
        PlanChangeRules.Amount a = PlanChangeRules.upgrade(99900, 119900, d);
        assertThat(a.chargeMinor()).isEqualTo(13500);
        assertThat(a.free()).isFalse();
    }

    @Test
    void p2_proToMax_monthly_16of30_is693() {
        assertThat(PlanChangeRules.upgrade(119900, 249900, new Days(16, 30)).chargeMinor()).isEqualTo(69300);
    }

    @Test
    void p3_plusToPro_yearly_200of365_is1095() {
        assertThat(PlanChangeRules.upgrade(999000, 1199000, new Days(200, 365)).chargeMinor()).isEqualTo(109500);
    }

    @Test
    void p4_plusMonthlyToPlusYearly_21of31_is9313_creditNeverCash() {
        PlanChangeRules.Amount a = PlanChangeRules.intervalUpgrade(99900, 999000, new Days(21, 31));
        assertThat(a.chargeMinor()).isEqualTo(931300);
        assertThat(a.creditMinor()).isEqualTo(67674);   // 999 × 21 / 31 = 676.74 EGP, a credit only
        // a credit bigger than the price never turns into money owed to the merchant
        assertThat(PlanChangeRules.intervalUpgrade(10_000_000, 999000, new Days(31, 31)).chargeMinor()).isZero();
    }

    @Test
    void f1_under5Egp_isFree() {
        // Plus → Pro (200 EGP difference) with 1 day of 31 left → 6.45 → 6 EGP: charged. 0 days rounding → free.
        assertThat(PlanChangeRules.upgrade(99900, 119900, new Days(1, 31)).free()).isFalse();
        PlanChangeRules.Amount tiny = PlanChangeRules.upgrade(99900, 119900, new Days(1, 50));   // 4 EGP
        assertThat(tiny.chargeMinor()).isEqualTo(400);
        assertThat(tiny.free()).isTrue();
    }

    @Test
    void d1_days_ceilLeft_roundTotal_neverZero() {
        OffsetDateTime start = OffsetDateTime.of(2026, 12, 1, 8, 0, 0, 0, ZoneOffset.UTC);
        OffsetDateTime end = start.plusDays(31);
        assertThat(PlanChangeRules.days(start, end, start.plusDays(10).plusHours(1))).isEqualTo(new Days(21, 31));
        assertThat(PlanChangeRules.days(start, end, start)).isEqualTo(new Days(31, 31));
        assertThat(PlanChangeRules.days(start, end, end.minusMinutes(1))).isEqualTo(new Days(1, 31));
        assertThat(PlanChangeRules.days(start, end, end.plusHours(1)).left()).isEqualTo(1);
        // a DST-shortened day (23 h) still counts as one day of the total
        assertThat(PlanChangeRules.days(start, start.plusHours(31 * 24 - 1), start).total()).isEqualTo(31);
    }
}
