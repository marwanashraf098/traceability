package com.traceability.billing.renewal;

import com.traceability.billing.kashier.KashierProvider;
import org.jobrunr.jobs.annotations.Job;
import org.jobrunr.jobs.annotations.Recurring;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.flyway.FlywayDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Kashier S5 — daily reminder (09:00 Africa/Cairo, before the 10:00 run) while ANY billing charge attempt is in
 * 'needs_review' (renewal or first payment): one operator email naming tenant + attempt ids only. A needs_review
 * subscription stays active (S6 must not downgrade it) until ops resolves the attempt.
 */
@Component
@ConditionalOnProperty(
    name = "org.jobrunr.background-job-server.enabled",
    havingValue = "true",
    matchIfMissing = true)
public class BillingRenewalReviewReminderJob {

    private final KashierProvider kashier;
    private final BillingRenewalAlerter alerter;
    private final JdbcTemplate ownerJdbc;

    public BillingRenewalReviewReminderJob(KashierProvider kashier, BillingRenewalAlerter alerter,
                                           @FlywayDataSource DataSource ownerDs) {
        this.kashier = kashier;
        this.alerter = alerter;
        this.ownerJdbc = new JdbcTemplate(ownerDs);
    }

    @Recurring(id = "billing-needs-review-reminder", cron = "0 9 * * *", zoneId = "Africa/Cairo")
    @Job(name = "Kashier billing — needs review reminder")
    public void run() {
        remind();
    }

    /** Returns how many attempts need review. */
    public int remind() {
        if (!kashier.available()) return 0;
        remindChargebacks();
        List<Map<String, Object>> rows = ownerJdbc.queryForList("""
                SELECT tenant_id, id, kind, mode, created_at FROM billing_charge_attempts
                 WHERE status = 'needs_review' ORDER BY created_at LIMIT 50
                """);
        if (rows.isEmpty()) return 0;
        Integer total = ownerJdbc.queryForObject(
                "SELECT count(*) FROM billing_charge_attempts WHERE status = 'needs_review'", Integer.class);
        String list = rows.stream().map(r -> "tenant " + r.get("tenant_id") + ", attempt " + r.get("id") + " ("
                + r.get("kind") + ", " + r.get("mode") + ", since " + r.get("created_at") + ")")
                .collect(Collectors.joining("\n"));
        alerter.alert(total + " billing charge attempt(s) still need review",
                "These attempts are blocked until ops resolves them (never charged again automatically):\n" + list);
        return total == null ? rows.size() : total;
    }

    /** S6a — open chargebacks (recorded by ops, not yet resolved): a separate email, never part of the review count. */
    int remindChargebacks() {
        List<Map<String, Object>> rows = ownerJdbc.queryForList("""
                SELECT tenant_id, id, kind, mode, charged_back_at FROM billing_charge_attempts
                 WHERE charged_back_at IS NOT NULL AND chargeback_resolved_at IS NULL
                 ORDER BY charged_back_at LIMIT 50
                """);
        if (rows.isEmpty()) return 0;
        String list = rows.stream().map(r -> "tenant " + r.get("tenant_id") + ", attempt " + r.get("id") + " ("
                + r.get("kind") + ", " + r.get("mode") + ", charged back " + r.get("charged_back_at") + ")")
                .collect(Collectors.joining("\n"));
        alerter.alert(rows.size() + " chargeback(s) still open",
                "These chargebacks were recorded and not yet resolved. When done: POST "
                        + "/api/v1/ops/billing/attempts/{id}/chargeback/resolve\n" + list);
        return rows.size();
    }
}
