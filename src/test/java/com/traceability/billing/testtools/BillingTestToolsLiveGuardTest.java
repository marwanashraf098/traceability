package com.traceability.billing.testtools;

import com.traceability.billing.BillingCardCipher;
import com.traceability.billing.BillingRollout;
import com.traceability.billing.checkout.BillingKashier;
import com.traceability.billing.entitlements.PlanLimitNotices;
import com.traceability.billing.kashier.KashierConfig;
import com.traceability.billing.kashier.KashierMode;
import com.traceability.billing.kashier.KashierProvider;
import com.traceability.billing.recovery.BillingNotices;
import com.traceability.billing.recovery.BillingRecoverySettings;
import com.traceability.billing.trial.BillingTrialReminderService;
import com.traceability.review.OpsSecretGuard;
import org.junit.jupiter.api.Test;
import javax.sql.DataSource;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Billing test tools — the live-mode guard and the switch, without a database. Every tool refuses 409
 * LIVE_MODE_REFUSED when the running Kashier mode is LIVE, before any database, Kashier or job work (l1–l4); with
 * KASHIER_MODE=live the tools are OFF at startup whatever the switch says (s1, filter f2); the switch off → 404 (s2,
 * f1, c1). Revert check: drop the mode check from {@link BillingTestTools#gate} → l1–l4 red.
 */
class BillingTestToolsLiveGuardTest {

    static final String OPS = "ops-secret-tools-unit";

    record Rig(BillingTestTools tools, JdbcTemplate jdbc, BillingKashier kashier, PlatformTransactionManager txm,
               BillingRollout rollout, BillingTrialReminderService reminders, PlanLimitNotices limits,
               BillingNotices notices) {}

    static Rig rig(KashierMode running) {
        MockEnvironment env = new MockEnvironment()
            .withProperty(BillingTestToolsSettings.SWITCH, "true")
            .withProperty(BillingTestToolsSettings.MODE, "test");     // configured test, but the RUNNING mode differs
        KashierProvider provider = mock(KashierProvider.class);
        when(provider.available()).thenReturn(true);
        KashierConfig config = mock(KashierConfig.class);
        when(config.mode()).thenReturn(running);
        when(provider.config()).thenReturn(config);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        BillingKashier kashier = mock(BillingKashier.class);
        PlatformTransactionManager txm = mock(PlatformTransactionManager.class);
        BillingRollout rollout = mock(BillingRollout.class);
        BillingTrialReminderService reminders = mock(BillingTrialReminderService.class);
        PlanLimitNotices limits = mock(PlanLimitNotices.class);
        BillingNotices notices = mock(BillingNotices.class);
        BillingTestTools tools = new BillingTestTools(new BillingTestToolsSettings(env), provider, rollout,
            mock(BillingCardCipher.class), kashier, mock(BillingRecoverySettings.class), reminders, notices,
            mock(DataSource.class), limits, jdbc, txm);
        return new Rig(tools, jdbc, kashier, txm, rollout, reminders, limits, notices);
    }

    static void assertLiveRefused(Function<BillingTestTools, BillingTestTools.Result> call) {
        Rig r = rig(KashierMode.LIVE);
        BillingTestTools.Result res = call.apply(r.tools());
        assertThat(res.status()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(res.body()).containsEntry("code", "LIVE_MODE_REFUSED");
        verifyNoInteractions(r.jdbc(), r.kashier(), r.txm(), r.rollout(), r.reminders(), r.limits(), r.notices());
    }

    @Test
    void l1_deleteCardToken_liveMode_refused_beforeAnything() {
        assertLiveRefused(t -> t.deleteCardToken(UUID.randomUUID(), true));
    }

    @Test
    void l2_endPeriodNow_liveMode_refused_beforeAnything() {
        assertLiveRefused(t -> t.endPeriodNow(UUID.randomUUID(), 0, true));
    }

    @Test
    void l3_backdate_liveMode_refused_beforeAnything_everyWhat() {
        for (String what : BillingTestTools.BACKDATE) {
            assertLiveRefused(t -> t.backdate(UUID.randomUUID(), what, 0, null, null, true));
        }
    }

    @Test
    void l4_runDaily_liveMode_refused_beforeAnything_everyJob() {
        for (String job : BillingTestTools.JOBS) {
            assertLiveRefused(t -> t.runDaily(UUID.randomUUID(), job, true));
        }
    }

    @Test
    void s1_switchOn_butKashierModeLive_toolsOff_atStartup() {
        MockEnvironment env = new MockEnvironment().withProperty(BillingTestToolsSettings.SWITCH, "true")
            .withProperty(BillingTestToolsSettings.MODE, "LIVE");
        assertThat(new BillingTestToolsSettings(env).enabled()).isFalse();
        assertThat(BillingTestToolsSettings.enabled(env)).isFalse();
    }

    @Test
    void s2_switchOffOrMissing_off_switchOnTestMode_on() {
        assertThat(BillingTestToolsSettings.enabled(new MockEnvironment())).isFalse();
        assertThat(BillingTestToolsSettings.enabled(new MockEnvironment()
            .withProperty(BillingTestToolsSettings.SWITCH, "false").withProperty(BillingTestToolsSettings.MODE, "test")))
            .isFalse();
        assertThat(BillingTestToolsSettings.enabled(new MockEnvironment()
            .withProperty(BillingTestToolsSettings.SWITCH, "true").withProperty(BillingTestToolsSettings.MODE, "test")))
            .isTrue();
    }

    @Test
    void f1_filter_switchOff_404_beforeTheBody_otherPathsUntouched() throws Exception {
        BillingTestToolsOffFilter f = new BillingTestToolsOffFilter(new MockEnvironment());
        for (String path : new String[] {"/api/v1/ops/billing/test/delete-card-token", "/api/v1/ops/billing/test/end-period-now",
                "/api/v1/ops/billing/test/backdate", "/api/v1/ops/billing/test/run-daily"}) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", path);
            req.setContent("{\"tenantId\":\"x\",\"apply\":true}".getBytes());
            MockHttpServletResponse res = new MockHttpServletResponse();
            MockFilterChain chain = new MockFilterChain();
            f.doFilter(req, res, chain);
            assertThat(res.getStatus()).isEqualTo(404);
            assertThat(chain.getRequest()).as("never reaches the controller").isNull();
            assertThat(req.getInputStream().read()).as("body not read").isEqualTo('{');
        }
        MockHttpServletRequest other = new MockHttpServletRequest("POST", "/api/v1/ops/billing/renew-now");
        MockFilterChain chain = new MockFilterChain();
        f.doFilter(other, new MockHttpServletResponse(), chain);
        assertThat(chain.getRequest()).as("renew-now is not a test tool").isNotNull();
    }

    @Test
    void f2_filter_switchOn_butKashierLive_404() throws Exception {
        BillingTestToolsOffFilter f = new BillingTestToolsOffFilter(new MockEnvironment()
            .withProperty(BillingTestToolsSettings.SWITCH, "true").withProperty(BillingTestToolsSettings.MODE, "live"));
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        f.doFilter(new MockHttpServletRequest("POST", "/api/v1/ops/billing/test/backdate"), res, chain);
        assertThat(res.getStatus()).isEqualTo(404);
        assertThat(chain.getRequest()).isNull();
    }

    @Test
    void c1_controller_switchOff_404_evenWithTheSecret_toolsNeverCalled() {
        BillingTestTools tools = mock(BillingTestTools.class);
        BillingTestToolsController c = new BillingTestToolsController(new BillingTestToolsSettings(new MockEnvironment()),
            new OpsSecretGuard(OPS), tools);
        Map<String, Object> body = Map.of("tenantId", UUID.randomUUID().toString(), "apply", true);
        assertThat(c.deleteCardToken(OPS, body).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(c.endPeriodNow(OPS, body).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(c.backdate(OPS, body).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(c.runDaily(OPS, body).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        verifyNoInteractions(tools);
    }
}
