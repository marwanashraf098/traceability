package com.traceability;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.integrations.bosta.ExchangeStateInterpreter;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * D4 (2026-12-02): {@link ExchangeStateInterpreter#onHoldSql} (the exchange_return_refused detector) and
 * {@link ExchangeStateInterpreter#isOnHold} (the webhook job) must read a Bosta exchange timeline identically.
 */
@Testcontainers
class ExchangeOnHoldSqlParityTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = TestPostgres.newContainer()
        .withDatabaseName("onhold_parity").withUsername("postgres").withPassword("postgres");

    static final ObjectMapper MAPPER = new ObjectMapper();

    static final List<String> CASES = List.of(
        // prod 7691061285 shape: on_hold is the latest dated step
        "{\"timeline\":[{\"value\":\"new\",\"done\":true,\"date\":\"2026-11-08T10:00:00.000Z\"}," +
            "{\"value\":\"out_for_exchange\",\"done\":true,\"date\":\"2026-11-09T09:00:00.000Z\"}," +
            "{\"value\":\"on_hold\",\"done\":true,\"date\":\"2026-11-11T12:00:00.000Z\"}," +
            "{\"value\":\"exchanged_returned\",\"done\":false}]}",
        // on_hold done, but a later step is dated
        "{\"timeline\":[{\"value\":\"on_hold\",\"done\":true,\"date\":\"2026-11-11T12:00:00Z\"}," +
            "{\"value\":\"exchanged_returned\",\"done\":true,\"date\":\"2026-11-12T12:00:00Z\"}]}",
        // on_hold done without a date (not read), in_transit dated
        "{\"timeline\":[{\"value\":\"in_transit\",\"done\":true,\"date\":\"2026-11-11T12:00:00Z\"}," +
            "{\"value\":\"on_hold\",\"done\":true}]}",
        // on_hold not done
        "{\"timeline\":[{\"value\":\"in_transit\",\"done\":true,\"date\":\"2026-11-11T12:00:00Z\"}," +
            "{\"value\":\"on_hold\",\"done\":false,\"date\":\"2026-11-12T12:00:00Z\"}]}",
        // upper-case / padded value, offset date
        "{\"timeline\":[{\"value\":\" On_Hold \",\"done\":true,\"date\":\"2026-11-11T14:00:00+02:00\"}]}",
        // zoneless date: skipped by both
        "{\"timeline\":[{\"value\":\"in_transit\",\"done\":true,\"date\":\"2026-11-10T12:00:00Z\"}," +
            "{\"value\":\"on_hold\",\"done\":true,\"date\":\"2026-11-11T12:00:00\"}]}",
        // equal dates: the first entry wins
        "{\"timeline\":[{\"value\":\"on_hold\",\"done\":true,\"date\":\"2026-11-11T12:00:00Z\"}," +
            "{\"value\":\"in_transit\",\"done\":true,\"date\":\"2026-11-11T12:00:00Z\"}]}",
        "{\"timeline\":[{\"value\":\"in_transit\",\"done\":true,\"date\":\"2026-11-11T12:00:00Z\"}," +
            "{\"value\":\"on_hold\",\"done\":true,\"date\":\"2026-11-11T12:00:00Z\"}]}",
        // done as a string, a garbage date
        "{\"timeline\":[{\"value\":\"on_hold\",\"done\":\"true\",\"date\":\"2026-11-11T12:00:00Z\"}," +
            "{\"value\":\"in_transit\",\"done\":true,\"date\":\"yesterday\"}]}",
        // no timeline / not an array / empty
        "{}", "{\"timeline\":{}}", "{\"timeline\":[]}");

    @Test
    void sqlAndJavaAgreeOnEveryShape() throws Exception {
        DriverManagerDataSource ds = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "postgres", "postgres");
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        ExchangeStateInterpreter interpreter = new ExchangeStateInterpreter();
        String sql = "SELECT COALESCE(" + ExchangeStateInterpreter.onHoldSql("?::jsonb") + ", false)";
        int onHold = 0;
        for (String c : CASES) {
            JsonNode raw = MAPPER.readTree(c);
            // onHoldSql names its raw expression more than once: bind it as often as it appears.
            int params = sql.split("\\?::jsonb", -1).length - 1;
            Object[] args = new Object[params];
            java.util.Arrays.fill(args, c);
            Boolean sqlAnswer = jdbc.queryForObject(sql, Boolean.class, args);
            boolean javaAnswer = interpreter.isOnHold(raw);
            assertThat(sqlAnswer).as(c).isEqualTo(javaAnswer);
            if (javaAnswer) onHold++;
        }
        assertThat(onHold).as("the set exercises both answers").isEqualTo(4);
    }
}
