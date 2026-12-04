package com.traceability.admin.search;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Super admin A2a — masked forms never contain the value they hide. */
class MaskingTest {

    @Test
    void phone() {
        assertThat(Masking.phone("01012345612")).isEqualTo("+20 10• ••• ••12");
        assertThat(Masking.phone("+20 101 234 5612")).isEqualTo("+20 10• ••• ••12");
        assertThat(Masking.phone("٠١٠١٢٣٤٥٦١٢")).isEqualTo("+20 10• ••• ••12");
        assertThat(Masking.phone("0221234567")).isEqualTo("•••• ••67");
        assertThat(Masking.phone("12")).isEqualTo("••••");
        assertThat(Masking.phone(null)).isNull();
        assertThat(Masking.phone("01012345612")).doesNotContain("012345").doesNotContain("1234");
    }

    @Test
    void name() {
        assertThat(Masking.name("Ahmed Mohamed")).isEqualTo("Ah••• M•••");
        assertThat(Masking.name("أحمد محمد علي")).isEqualTo("أح••• م••• ع•••");
        assertThat(Masking.name("A")).isEqualTo("•••");
        assertThat(Masking.name("Ahmed Mohamed")).doesNotContain("Ahmed").doesNotContain("Mohamed");
    }

    @Test
    void email() {
        assertThat(Masking.email("owner@gmail.com")).isEqualTo("o•••@g•••.com");
        assertThat(Masking.email("owner@gmail.com")).doesNotContain("owner").doesNotContain("gmail");
        assertThat(Masking.email("nope")).isEqualTo("•••");
    }
}
