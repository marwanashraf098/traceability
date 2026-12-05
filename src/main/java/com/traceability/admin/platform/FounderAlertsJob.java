package com.traceability.admin.platform;

import org.jobrunr.jobs.annotations.Job;
import org.jobrunr.jobs.annotations.Recurring;
import org.springframework.stereotype.Component;

/**
 * Super admin A3b — founder alerts every 2 minutes (UTC, per RecurringJobZonesTest). Off unless ADMIN_ALERTS_ENABLED;
 * no retries (the next run is two minutes away). See {@link FounderAlerts}.
 */
@Component
public class FounderAlertsJob {

    private final FounderAlerts alerts;

    public FounderAlertsJob(FounderAlerts alerts) {
        this.alerts = alerts;
    }

    @Recurring(id = "admin-founder-alerts", cron = "*/2 * * * *", zoneId = "UTC")
    @Job(name = "Admin founder alerts", retries = 0)
    public void run() {
        // Never let a failure end the run with an exception: the recurring job simply runs again in 2 minutes, and a
        // notice that wasn't delivered is still pending in admin_alert_state then.
        try {
            alerts.run();
        } catch (RuntimeException e) {
            org.slf4j.LoggerFactory.getLogger(FounderAlertsJob.class)
                    .warn("founder alerts run failed ({})", e.getClass().getSimpleName());
        }
    }
}
