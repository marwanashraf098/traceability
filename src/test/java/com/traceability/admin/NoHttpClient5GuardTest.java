package com.traceability.admin;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Super admin A1b review item 5. Apache httpclient5 must never be on the classpath: Spring Boot's RestTemplateBuilder
 * then picks HttpComponentsClientHttpRequestFactory for EVERY client and the configured read timeouts are lost
 * (JobServerResilienceConfigTest.r4 caught it through the symptom; this pins the cause). webauthn-server-core brings
 * it for its unused FIDO metadata downloader — pom.xml excludes it.
 *
 * Revert check (2026-12-04): the pom exclusion removed → g1 red.
 */
class NoHttpClient5GuardTest {

    @Test
    void g1_httpclient5NotOnClasspath() {
        assertThatThrownBy(() -> Class.forName("org.apache.hc.client5.http.impl.classic.HttpClients"))
                .isInstanceOf(ClassNotFoundException.class);
    }
}
