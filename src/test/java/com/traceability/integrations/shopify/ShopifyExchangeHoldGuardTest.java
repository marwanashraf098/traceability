package com.traceability.integrations.shopify;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Returns → Shopify R4 (approved 2026-12-08) — the exchange-hold write surface stays exactly what was approved: the
 * return WITH its exchange line (appliedDiscount only — never a fee), returnProcess of the exchange line, a move of the
 * fulfillment order to the Traced Main location only, a hold (OTHER, traced-exchange), the release of Traced's own hold
 * + AWAITING_PAYMENT only, the fulfilment at dispatch (the eleventh named stock write), and the undo (refundCreate
 * restockType CANCEL, no transaction). Never orderMarkAsPaid (R5), never a notification.
 */
class ShopifyExchangeHoldGuardTest {

    static final Path MAIN = ShopifyReturnsWriteGuardTest.MAIN;
    static final String IMPL = ShopifyReturnsWriteGuardTest.R4_IMPL;
    static final String SERVICE = "com/traceability/portal/ShopifyExchangeHoldService.java";
    static final String SYNC = "com/traceability/portal/ShopifyReturnSyncService.java";

    static final Pattern FULFILMENT_MUTATION = Pattern.compile(
        "\\b(fulfillmentCreate|fulfillmentCreateV2|fulfillmentOrderMove|fulfillmentOrderHold|fulfillmentOrderReleaseHold|" +
        "fulfillmentOrderSplit|fulfillmentOrderMerge|fulfillmentOrderCancel|fulfillmentOrderClose|fulfillmentOrderOpen|" +
        "fulfillmentOrdersSetFulfillmentDeadline|fulfillmentOrderReschedule|orderMarkAsPaid|orderEditBegin)\\s*\\(\\s*[a-zA-Z]+\\s*:");

    /** g1: nothing but what was approved goes out — no fee, no money, no restock but CANCEL, no notification. */
    @Test
    void g1_gateway_neverSendsFees_money_restock_orNotifies() throws IOException {
        String impl = Files.readString(MAIN.resolve(IMPL));
        for (String banned : List.of("restockingFee", "returnShippingFee", "financialTransfer", "refundShipping",
                "refundDuties", "storeCreditRefund", "refundMethods", "\"kind\", \"REFUND\"", "parentId", "\"RESTOCKED\"",
                "\"RETURN\"", "\"NO_RESTOCK\"", "\"notifyCustomer\", true", "\"notify\", true", "\"notifyMerchant\", true",
                "orderMarkAsPaid", "allowOverRefunding", "\"shipping\"")) {
            assertThat(impl).as(banned).doesNotContain(banned);
        }
        assertThat(impl).contains("RESTOCK_TYPE = \"CANCEL\"").contains("put(\"restockType\", RESTOCK_TYPE)");
        assertThat(impl).contains("input.putArray(\"transactions\");");
        assertThat(impl).contains("@idempotent(key: $key)");
        assertThat(impl).contains("put(\"reason\", \"OTHER\")").contains("put(\"handle\", HOLD_HANDLE)");
        assertThat(ShopifyExchangeHoldGateway.HOLD_HANDLE).isEqualTo("traced-exchange");
        // the only money in a create is the exchange line's appliedDiscount
        assertThat(impl.split("appliedDiscount", -1).length - 1).isEqualTo(1);
    }

    /** g2: fulfillment-order mutations exist in the R4 gateway only, and only the four approved ones. */
    @Test
    void g2_fulfillmentMutations_onlyInTheR4Gateway() throws IOException {
        Set<String> found = new TreeSet<>();
        for (Map.Entry<String, String> e : ShopifyReturnsWriteGuardTest.sources().entrySet()) {
            Matcher m = FULFILMENT_MUTATION.matcher(e.getValue());
            while (m.find()) {
                assertThat(e.getKey()).as("fulfilment mutation %s", m.group(1)).isEqualTo(IMPL);
                found.add(m.group(1));
            }
        }
        assertThat(found).containsExactlyInAnyOrder("fulfillmentCreate", "fulfillmentOrderMove", "fulfillmentOrderHold",
            "fulfillmentOrderReleaseHold");
    }

    /** g3: the gateway's writes have their approved callers only. */
    @Test
    void g3_gatewayCallers() throws IOException {
        Map<String, String> callers = Map.of(
            ".returnCreateWithExchange(", SYNC,
            ".returnProcessExchange(", SERVICE,
            ".fulfillmentOrderMove(", SERVICE,
            ".fulfillmentOrderHold(", SERVICE,
            ".fulfillmentOrderReleaseHold(", SERVICE,
            ".fulfillmentCreate(", SERVICE,
            ".exchangeLineCancel(", SERVICE);
        for (Map.Entry<String, String> e : ShopifyReturnsWriteGuardTest.sources().entrySet()) {
            for (Map.Entry<String, String> c : callers.entrySet()) {
                if (e.getValue().contains(c.getKey())) assertThat(e.getKey()).as(c.getKey()).isEqualTo(c.getValue());
            }
        }
    }

    /** g4: shopify_exchange_holds has ONE writer. */
    @Test
    void g4_holdRows_oneWriter() throws IOException {
        Pattern write = Pattern.compile("(?i)(INSERT\\s+INTO|UPDATE|DELETE\\s+FROM)\\s+shopify_exchange_holds\\b");
        for (Map.Entry<String, String> e : ShopifyReturnsWriteGuardTest.sources().entrySet()) {
            if (write.matcher(e.getValue()).find()) assertThat(e.getKey()).isEqualTo(SERVICE);
        }
    }

    /** g5: a fulfillment order is moved only to the Traced Main location, and only after Traced's own stock check. */
    @Test
    void g5_move_onlyToMain_afterStockCheck() throws IOException {
        String svc = Files.readString(MAIN.resolve(SERVICE));
        int call = svc.indexOf("gw.fulfillmentOrderMove(");
        assertThat(call).isPositive();
        assertThat(svc.indexOf("gw.fulfillmentOrderMove(", call + 1)).as("one call site").isNegative();
        String line = svc.substring(call, svc.indexOf(';', call));
        assertThat(line).contains("c.mainGid()");
        String before = svc.substring(svc.lastIndexOf("// 3. move", call), call);
        assertThat(before).contains("stockAllows(");
    }

    /** g6: the gateway interface has no other write. */
    @Test
    void g6_interface_hasNoOtherWrite() {
        Set<String> names = new TreeSet<>();
        for (Method m : ShopifyExchangeHoldGateway.class.getDeclaredMethods()) names.add(m.getName());
        assertThat(names).containsExactlyInAnyOrder("returnCreateWithExchange", "returnProcessExchange", "exchangeState",
            "prices", "fulfillmentOrderMove", "fulfillmentOrderHold", "fulfillmentOrderReleaseHold", "fulfillmentCreate",
            "exchangeLineCancel");
    }
}
