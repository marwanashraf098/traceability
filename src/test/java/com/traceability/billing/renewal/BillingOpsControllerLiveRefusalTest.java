package com.traceability.billing.renewal;

import com.traceability.billing.checkout.BillingKashier;
import com.traceability.billing.kashier.KashierProvider;
import com.traceability.review.OpsSecretGuard;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import javax.sql.DataSource;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Kashier S5 — renew-now is permanently TEST-ONLY: with Kashier running in LIVE mode it refuses before looking at any
 * subscription and never renews. (The live-mode-subscription refusal under test mode is in BillingRenewalHttpAppUserTest.)
 */
class BillingOpsControllerLiveRefusalTest {

    @Test
    void o1_liveMode_refused_nothingRenewed() {
        KashierProvider provider = mock(KashierProvider.class);
        when(provider.available()).thenReturn(true);
        BillingRenewalService service = mock(BillingRenewalService.class);
        when(service.runningMode()).thenReturn("live");
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        BillingOpsController c = new BillingOpsController(new OpsSecretGuard("s3cret-ops"), provider, service,
            mock(BillingKashier.class), mock(DataSource.class), jdbc, mock(PlatformTransactionManager.class));

        var res = c.renewNow("s3cret-ops", Map.of("tenantId", UUID.randomUUID().toString()));
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(res.getBody()).containsEntry("code", "LIVE_MODE_REFUSED");
        verify(service, never()).renew(any(), any(), any(), any(), org.mockito.ArgumentMatchers.anyBoolean());
        verifyNoInteractions(jdbc);
    }
}
