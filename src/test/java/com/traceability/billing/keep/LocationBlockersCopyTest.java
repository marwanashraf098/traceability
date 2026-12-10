package com.traceability.billing.keep;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Every reason a location is busy has owner-facing copy in English AND Arabic (the row's sentence), and every reason
 * Traced acts on has a confirm-step action line in both — a new {@link LocationBlockers.Kind} without them fails here.
 * Only IN_TRANSIT_FROM has no action (nothing to do: received normally).
 */
class LocationBlockersCopyTest {

    @Test
    void everyKind_hasRowCopy_andAnActionUnlessNothingToDo() {
        for (LocationBlockers.Kind k : LocationBlockers.Kind.values()) {
            LocationBlockers.Blocker b = new LocationBlockers.Blocker(k, UUID.randomUUID(), "Zamalek bazar",
                UUID.randomUUID(), UUID.randomUUID(), "Zamalk", 2);
            String en = LocationBlockers.text(b, false), ar = LocationBlockers.text(b, true);
            assertThat(en).as(k + " EN").isNotBlank().doesNotContain("null");
            assertThat(ar).as(k + " AR").isNotBlank().doesNotContain("null").isNotEqualTo(en);
            assertThat(ar).as(k + " AR is Arabic").containsPattern("[\\u0600-\\u06FF]");
            if (k == LocationBlockers.Kind.IN_TRANSIT_FROM) {
                assertThat(LocationBlockers.action(b, false)).isNull();
                assertThat(LocationBlockers.action(b, true)).isNull();
            } else {
                assertThat(LocationBlockers.action(b, false)).as(k + " action EN").isNotBlank();
                assertThat(LocationBlockers.action(b, true)).as(k + " action AR").isNotBlank()
                    .containsPattern("[\\u0600-\\u06FF]");
            }
        }
    }

    @Test
    void copy_namesThePiecesAndTheBazar() {
        var live = new LocationBlockers.Blocker(LocationBlockers.Kind.BAZAR_LIVE, UUID.randomUUID(), "Zamalek",
            UUID.randomUUID(), UUID.randomUUID(), "Zamalk", 0);
        assertThat(LocationBlockers.action(live, false)).isEqualTo("Ends bazar “Zamalk”");
        var prep = new LocationBlockers.Blocker(LocationBlockers.Kind.PREPARING_TRANSFER, UUID.randomUUID(), "Showroom",
            UUID.randomUUID(), null, "Main Warehouse", 2);
        assertThat(LocationBlockers.action(prep, false)).isEqualTo("Cancels 1 transfer being prepared (2 pieces)");
        assertThat(LocationBlockers.text(prep, false)).contains("Main Warehouse").contains("2 pieces");
    }
}
