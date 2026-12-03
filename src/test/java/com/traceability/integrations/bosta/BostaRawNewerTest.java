package com.traceability.integrations.bosta;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * r2 (2026-12-03, prod 7691061285): {@link BostaWebhookJob#newer} compares Bosta's updatedAt as real instants. As text,
 * Bosta's v0 JS date ("Sat Nov 21 …") sorts before an older "Thu Nov 05 …", and the repair restored the older payload.
 */
class BostaRawNewerTest {

    static final ObjectMapper M = new ObjectMapper();

    /** prod 7691061285 shipments.raw updatedAt (21 Nov, code 105) and its exchanges snapshot (5 Nov, code 10). */
    static final String SHIP_21_NOV = "Sat Nov 21 2026 21:45:25 GMT+0000 (Coordinated Universal Time)";
    static final String EX_5_NOV    = "Thu Nov 05 2026 14:16:58 GMT+0000 (Coordinated Universal Time)";

    private static JsonNode raw(int code, String updatedAt) throws Exception {
        return M.readTree("{\"state\":{\"code\":" + code + "},\"updatedAt\":" + M.writeValueAsString(updatedAt) + "}");
    }

    @Test
    void r2_jsDates_theRealLaterOneWins_eitherWayRound() throws Exception {
        JsonNode ship = raw(105, SHIP_21_NOV), ex = raw(10, EX_5_NOV);
        assertThat(BostaWebhookJob.newer(ship, ex).path("state").path("code").asInt()).isEqualTo(105);
        // reversed: the exchanges snapshot really is newer → it wins
        JsonNode olderShip = raw(10, EX_5_NOV), newerEx = raw(105, SHIP_21_NOV);
        assertThat(BostaWebhookJob.newer(olderShip, newerEx).path("state").path("code").asInt()).isEqualTo(105);
    }

    @Test
    void r2_isoAgainstJs_mixed() throws Exception {
        // ISO 21 Nov 21:45:25Z vs JS 5 Nov — and ISO earlier than JS by one second.
        assertThat(BostaWebhookJob.newer(raw(105, "2026-11-21T21:45:25.933Z"), raw(10, EX_5_NOV))
            .path("state").path("code").asInt()).isEqualTo(105);
        assertThat(BostaWebhookJob.newer(raw(10, "2026-11-21T21:45:24Z"), raw(105, SHIP_21_NOV))
            .path("state").path("code").asInt()).isEqualTo(105);
    }

    @Test
    void r2_unreadableOrEqual_shipmentsWins() throws Exception {
        assertThat(BostaWebhookJob.newer(raw(1, "garbage"), raw(2, SHIP_21_NOV)).path("state").path("code").asInt()).isEqualTo(1);
        assertThat(BostaWebhookJob.newer(raw(1, SHIP_21_NOV), raw(2, "")).path("state").path("code").asInt()).isEqualTo(1);
        assertThat(BostaWebhookJob.newer(raw(1, SHIP_21_NOV), raw(2, SHIP_21_NOV)).path("state").path("code").asInt()).isEqualTo(1);
        assertThat(BostaWebhookJob.newer(raw(1, "2026-11-21T21:45:25Z"), raw(2, SHIP_21_NOV)).path("state").path("code").asInt()).isEqualTo(1);
        assertThat(BostaWebhookJob.newer(null, raw(2, SHIP_21_NOV)).path("state").path("code").asInt()).isEqualTo(2);
    }
}
