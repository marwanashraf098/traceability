package com.traceability.billing.kashier;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class KashierAmountTest {

    @Test
    void a1_minorToMajor_twoDecimals() {
        assertThat(KashierAmount.ofMinor(99_900).toMajor()).isEqualTo("999.00");
        assertThat(KashierAmount.ofMinor(25).toMajor()).isEqualTo("0.25");
        assertThat(KashierAmount.ofMinor(100_050).toMajor()).isEqualTo("1000.50");
        assertThat(KashierAmount.ofMinor(3_000_000).toMajor()).isEqualTo("30000.00");
    }

    @Test
    void a2_roundTrip() {
        for (long m : new long[] {25, 26, 99, 100, 101, 999, 99_900, 149_999, 1_234_567, 3_000_000}) {
            assertThat(KashierAmount.parseMajor(KashierAmount.ofMinor(m).toMajor())).isEqualTo(m);
        }
    }

    @Test
    void a3_limits() {
        assertThatThrownBy(() -> KashierAmount.ofMinor(24)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> KashierAmount.ofMinor(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> KashierAmount.ofMinor(-100)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> KashierAmount.ofMinor(3_000_001)).isInstanceOf(IllegalArgumentException.class);
        assertThat(KashierAmount.ofMinor(3_000_001, 5_000_000).minor()).isEqualTo(3_000_001);
        assertThatThrownBy(() -> KashierAmount.ofMinor(1_001, 1_000)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void a4_parseMajor_shapes() {
        assertThat(KashierAmount.parseMajor("999")).isEqualTo(99_900);
        assertThat(KashierAmount.parseMajor("999.5")).isEqualTo(99_950);
        assertThat(KashierAmount.parseMajor(" 3 ")).isEqualTo(300);
        assertThat(KashierAmount.parseMajor("0.01")).isEqualTo(1);   // Kashier's data is compared, not refused
        assertThatThrownBy(() -> KashierAmount.parseMajor("0.255")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> KashierAmount.parseMajor("-1.00")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> KashierAmount.parseMajor("abc")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> KashierAmount.parseMajor(null)).isInstanceOf(IllegalArgumentException.class);
    }
}
