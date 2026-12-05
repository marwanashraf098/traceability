package com.traceability.admin.merchants;

import com.traceability.admin.merchants.ActivityStatus.Signals;
import com.traceability.admin.merchants.ActivityStatus.Status;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Super admin A3a — {@link ActivityStatus}: one test per status, the window edges and the documented precedence.
 *
 * Revert checks (2026-12-05): precedence of SHOPIFY_DISCONNECTED moved below ACTIVE → p2 red; ACTIVE_WINDOW used for
 * went-quiet instead of QUIET_AFTER → q2 red; RECEIVING made to need pieces only (activity ignored) → r2 red.
 */
class ActivityStatusTest {

    static final Instant NOW = Instant.parse("2026-12-05T12:00:00Z");

    static Instant ago(long days) {
        return NOW.minus(Duration.ofDays(days));
    }

    static Status of(boolean test, boolean storeEver, boolean connected, long pieces, Instant activity, Instant packing) {
        return ActivityStatus.classify(new Signals(test, storeEver, connected, pieces, activity, packing), NOW);
    }

    @Test
    void t1_testFlagWinsOverEverything() {
        assertThat(of(true, true, false, 50, ago(1), ago(1))).isEqualTo(Status.TEST);
        assertThat(of(true, false, false, 0, null, null)).isEqualTo(Status.TEST);
    }

    @Test
    void s1_signedUpOnly() {
        assertThat(of(false, false, false, 0, null, null)).isEqualTo(Status.SIGNED_UP_ONLY);
    }

    @Test
    void i1_integratedOnly_storeConnectedNoPieces() {
        assertThat(of(false, true, true, 0, null, null)).isEqualTo(Status.INTEGRATED_ONLY);
    }

    @Test
    void r1_receiving_piecesNoPacking() {
        assertThat(of(false, true, true, 120, ago(1), null)).isEqualTo(Status.RECEIVING);
    }

    @Test
    void r2_receiving_activityBetweenActiveAndQuietWindows() {
        // Packed 10 days ago: not active (7 d), not quiet (14 d) → still busy in the warehouse.
        assertThat(of(false, true, true, 0, ago(10), ago(10))).isEqualTo(Status.RECEIVING);
    }

    @Test
    void a1_active_packingWithinSevenDays() {
        assertThat(of(false, true, true, 300, ago(0), ago(6))).isEqualTo(Status.ACTIVE);
        assertThat(of(false, true, true, 300, ago(7), NOW.minus(Duration.ofDays(7)))).isEqualTo(Status.ACTIVE);
    }

    @Test
    void a2_justOutsideTheActiveWindow_isNotActive() {
        assertThat(of(false, true, true, 300, ago(8), ago(8))).isEqualTo(Status.RECEIVING);
    }

    @Test
    void q1_wentQuiet_hadActivityNoneInFourteenDays() {
        assertThat(of(false, true, true, 300, ago(15), ago(20))).isEqualTo(Status.WENT_QUIET);
    }

    @Test
    void q2_fourteenDaysExactlyIsNotYetQuiet() {
        assertThat(of(false, true, true, 300, ago(14), ago(20))).isEqualTo(Status.RECEIVING);
    }

    @Test
    void d1_shopifyDisconnected_hadAStoreNoneConnected() {
        assertThat(of(false, true, false, 0, null, null)).isEqualTo(Status.SHOPIFY_DISCONNECTED);
    }

    @Test
    void p2_disconnectedRanksAboveActive() {
        assertThat(of(false, true, false, 300, ago(1), ago(1))).isEqualTo(Status.SHOPIFY_DISCONNECTED);
    }

    @Test
    void p3_noStoreEverIsNotDisconnected() {
        assertThat(of(false, false, false, 10, ago(1), ago(1))).isEqualTo(Status.ACTIVE);
    }

    @Test
    void j1_junkHint_signedUpOverFourteenDaysAgoNoActivity() {
        Signals none = new Signals(false, false, false, 0, null, null);
        assertThat(ActivityStatus.noActivityAfterSignup(ago(15), none, NOW)).isTrue();
        assertThat(ActivityStatus.noActivityAfterSignup(ago(13), none, NOW)).isFalse();
        Signals some = new Signals(false, true, true, 1, null, null);
        assertThat(ActivityStatus.noActivityAfterSignup(ago(30), some, NOW)).isFalse();
    }

    @Test
    void n1_testLikeNames() {
        for (String n : new String[] {"Test shop", "my-test", "TEST123", "Demo store", "asdf", "123", "ab", "xxxx"}) {
            assertThat(MerchantsService.TEST_LIKE.matcher(n).find()).as(n).isTrue();
        }
        for (String n : new String[] {"Nile Threads", "The Snouts", "Contest Wear", "Testa Rossa", "Barakat"}) {
            assertThat(MerchantsService.TEST_LIKE.matcher(n).find()).as(n).isFalse();
        }
    }
}
