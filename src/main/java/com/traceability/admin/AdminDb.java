package com.traceability.admin;

import com.traceability.tenancy.DataSourceConfig;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.function.Supplier;

/**
 * The admin panel's own pool: 2 connections as {@code traced_admin} (not BYPASSRLS; it can reach the admin tables
 * only). Deliberately NOT a {@code DataSource} bean — Spring Boot would otherwise pick it up (health indicator,
 * auto-configuration) and the app's health would depend on the admin role being able to log in. The pool starts
 * lazily (first use), so the app starts before ops has given the role LOGIN.
 *
 * <p>Off (no pool) while {@link AdminSettings#enabled()} is false.
 */
@Component
public class AdminDb {

    private final AdminSettings settings;
    private final HikariDataSource ds;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    public AdminDb(AdminSettings settings) {
        this.settings = settings;
        if (!settings.enabled()) {
            this.ds = null;
            this.jdbc = null;
            this.tx = null;
            return;
        }
        HikariDataSource d = new HikariDataSource();
        d.setJdbcUrl(settings.dbUrl());
        d.setUsername(settings.dbUser());
        d.setPassword(settings.dbPassword());
        d.setDriverClassName("org.postgresql.Driver");
        d.setMaximumPoolSize(2);
        d.setMinimumIdle(0);
        d.setConnectionTimeout(5000);
        d.setLeakDetectionThreshold(20000);
        d.setPoolName("admin-pool");
        d.setConnectionInitSql("SET statement_timeout = '10s'");
        DataSourceConfig.applyNetworkSafety(d, 30, 120000);
        this.ds = d;
        this.jdbc = new JdbcTemplate(d);
        this.tx = new TransactionTemplate(new DataSourceTransactionManager(d));
    }

    public boolean available() {
        return ds != null;
    }

    public AdminSettings settings() {
        return settings;
    }

    public JdbcTemplate jdbc() {
        if (jdbc == null) throw new IllegalStateException("admin panel is off");
        return jdbc;
    }

    public <T> T inTx(Supplier<T> work) {
        if (tx == null) throw new IllegalStateException("admin panel is off");
        return tx.execute(s -> work.get());
    }

    @PreDestroy
    void close() {
        if (ds != null) ds.close();
    }
}
