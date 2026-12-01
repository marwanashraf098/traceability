package com.traceability.billing.webhook;

import com.traceability.billing.kashier.KashierConfig;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Kashier S3 — billing off everywhere → the webhook path answers 404 and the body is never read (an input stream
 * that counts every read stays at 0) and the controller is never reached. On (flag or a listed tenant) → passes.
 */
class KashierWebhookOffFilterTest {

    @Test
    void o1_off_404_bodyNeverRead_controllerNeverReached() throws Exception {
        AtomicInteger reads = new AtomicInteger();
        MockHttpServletRequest req = request(reads);
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        new KashierWebhookOffFilter(new MockEnvironment()).doFilter(req, res, chain);

        assertThat(res.getStatus()).isEqualTo(404);
        assertThat(reads.get()).as("the body must not be read").isZero();
        assertThat(chain.getRequest()).as("the controller must not run").isNull();
    }

    @Test
    void o2_on_byFlag_orByTenantList_passes() throws Exception {
        for (MockEnvironment env : new MockEnvironment[] {
                new MockEnvironment().withProperty("traced.billing.enabled", "true"),
                new MockEnvironment().withProperty("traced.billing.tenants", UUID.randomUUID().toString())}) {
            MockFilterChain chain = new MockFilterChain();
            MockHttpServletResponse res = new MockHttpServletResponse();
            new KashierWebhookOffFilter(env).doFilter(request(new AtomicInteger()), res, chain);
            assertThat(chain.getRequest()).isNotNull();
            assertThat(res.getStatus()).isEqualTo(200);
        }
    }

    @Test
    void o3_otherPaths_untouched() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/webhooks/bosta");
        MockFilterChain chain = new MockFilterChain();
        new KashierWebhookOffFilter(new MockEnvironment()).doFilter(req, new MockHttpServletResponse(), chain);
        assertThat(chain.getRequest()).isNotNull();
    }

    private static MockHttpServletRequest request(AtomicInteger reads) {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", KashierConfig.WEBHOOK_PATH) {
            @Override
            public ServletInputStream getInputStream() {
                return new ServletInputStream() {
                    @Override public int read() { reads.incrementAndGet(); return -1; }
                    @Override public int read(byte[] b, int off, int len) { reads.incrementAndGet(); return -1; }
                    @Override public boolean isFinished() { return true; }
                    @Override public boolean isReady() { return true; }
                    @Override public void setReadListener(ReadListener l) {}
                };
            }
        };
        req.setContentType("application/json");
        return req;
    }
}
