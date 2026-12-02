package com.traceability.billing.renewal;

import com.traceability.billing.kashier.KashierClient;
import com.traceability.billing.kashier.KashierClient.Outcome;
import org.junit.jupiter.api.Test;

import static com.traceability.billing.renewal.RenewalClassification.Kind.AMBIGUOUS;
import static com.traceability.billing.renewal.RenewalClassification.Kind.CAPTURED;
import static com.traceability.billing.renewal.RenewalClassification.Kind.CARD_DECLINED;
import static com.traceability.billing.renewal.RenewalClassification.Kind.NOT_SENT;
import static com.traceability.billing.renewal.RenewalClassification.Kind.REJECTED;
import static org.assertj.core.api.Assertions.assertThat;

/** Kashier S5 — the classification table (answer 2, 2026-12-02). */
class RenewalClassificationTest {

    static KashierClient.PaymentResult r(Outcome o, String code) {
        return new KashierClient.PaymentResult(o, 400, "FAILURE", code, null, null);
    }

    @Test
    void t1_table() {
        assertThat(RenewalClassification.of(r(Outcome.SUCCEEDED, "00"))).isEqualTo(CAPTURED);
        assertThat(RenewalClassification.of(r(Outcome.AMBIGUOUS, "already_paid"))).isEqualTo(AMBIGUOUS);
        assertThat(RenewalClassification.of(null)).isEqualTo(AMBIGUOUS);
        assertThat(RenewalClassification.of(r(Outcome.NOT_SENT, null))).isEqualTo(NOT_SENT);
        // Card problems → declined → past_due.
        assertThat(RenewalClassification.of(r(Outcome.DECLINED, "invalid_card"))).isEqualTo(CARD_DECLINED);
        for (String issuer : new String[] {"05", "51", "54", "14", "41", "43", "57", "61", "65", "68", "91", "N7"}) {
            assertThat(RenewalClassification.of(r(Outcome.DECLINED, issuer))).as(issuer).isEqualTo(CARD_DECLINED);
        }
        // Our side → failed + alert, subscription untouched.
        for (String ours : new String[] {"not_authorized", "amount_too_small", "agreement_incomplete",
                "customer_required", "INVALID_REQUEST", "other", "00"}) {
            assertThat(RenewalClassification.of(r(Outcome.DECLINED, ours))).as(ours).isEqualTo(REJECTED);
        }
        assertThat(RenewalClassification.of(r(Outcome.DECLINED, null))).isEqualTo(REJECTED);
    }
}
