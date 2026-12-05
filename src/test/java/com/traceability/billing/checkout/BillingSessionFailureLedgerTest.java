package com.traceability.billing.checkout;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.traceability.billing.kashier.KashierException;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 2026-12-05: a "Use another card" session refused by Kashier (HTTP 403) left only code session_not_created on the
 * ledger. The first_payment_failed / recovery_payment_failed rows now carry Kashier's HTTP status, outcome and safe
 * code — never a body.
 *
 * Revert check: drop putKashierRefusal from either catch → l2 red.
 */
class BillingSessionFailureLedgerTest {

    @Test
    void l1_kashierRefusal_statusOutcomeCode() {
        ObjectNode d = new ObjectMapper().createObjectNode();
        BillingCheckoutService.putKashierRefusal(d,
                new KashierException("createSession", KashierException.Kind.REJECTED, 403, "forbidden"));
        assertThat(d.get("http_status").asInt()).isEqualTo(403);
        assertThat(d.get("kashier_outcome").asText()).isEqualTo("rejected");
        assertThat(d.get("kashier_code").asText()).isEqualTo("forbidden");

        ObjectNode noCode = new ObjectMapper().createObjectNode();
        BillingCheckoutService.putKashierRefusal(noCode,
                new KashierException("createSession", KashierException.Kind.AMBIGUOUS, 0, null));
        assertThat(noCode.get("http_status").asInt()).isZero();
        assertThat(noCode.has("kashier_code")).isFalse();

        ObjectNode invalid = new ObjectMapper().createObjectNode();
        BillingCheckoutService.putKashierRefusal(invalid, new IllegalArgumentException("x"));
        assertThat(invalid.get("kashier_outcome").asText()).isEqualTo("invalid_request");
        assertThat(invalid.has("http_status")).isFalse();
    }

    @Test
    void l2_bothSessionFailureRows_carryIt() throws Exception {
        String src = Files.readString(Path.of(
                "src/main/java/com/traceability/billing/checkout/BillingCheckoutService.java"));
        int first = src.indexOf("'first_payment_failed'");
        int recovery = src.indexOf("'recovery_payment_failed'");
        assertThat(first).isPositive();
        assertThat(recovery).isPositive();
        // each insert is preceded (within its block) by putKashierRefusal(d, …)
        assertThat(src.substring(Math.max(0, first - 400), first)).contains("putKashierRefusal(d, ");
        assertThat(src.substring(Math.max(0, recovery - 400), recovery)).contains("putKashierRefusal(d, ");
    }
}
