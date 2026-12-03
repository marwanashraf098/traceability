package com.traceability.admin;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

@Configuration
public class AdminConfig {

    private static final Logger log = LoggerFactory.getLogger(AdminConfig.class);

    @Bean
    public AdminSettings adminSettings(Environment env) {
        AdminSettings s = AdminSettings.from(env);
        log.info("Admin panel: {}", s.enabled() ? "on for host " + s.host() : "off (ADMIN_* not set)");
        return s;
    }
}
