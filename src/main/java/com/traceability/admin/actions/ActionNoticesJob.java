package com.traceability.admin.actions;

import org.jobrunr.jobs.annotations.Job;
import org.jobrunr.jobs.annotations.Recurring;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Super admin A4a — every 2 minutes (UTC): re-sends action notices not yet delivered to every active founder, and
 * expires confirmed runs not executed within 10 minutes. No retries (the next run is two minutes away).
 */
@Component
public class ActionNoticesJob {

    private final ActionNotices notices;
    private final AdminActionsService actions;
    private final com.traceability.admin.AdminDb db;

    public ActionNoticesJob(ActionNotices notices, AdminActionsService actions, com.traceability.admin.AdminDb db) {
        this.notices = notices;
        this.actions = actions;
        this.db = db;
    }

    @Recurring(id = "admin-action-notices", cron = "*/2 * * * *", zoneId = "UTC")
    @Job(name = "Admin action notices + expiry", retries = 0)
    public void run() {
        if (!db.settings().enabled()) return;
        try {
            actions.expireStale();
            actions.settleStuckBillingRuns();
        } catch (RuntimeException e) {
            LoggerFactory.getLogger(ActionNoticesJob.class).warn("admin action expiry failed ({})",
                    e.getClass().getSimpleName());
        }
        notices.deliver();
    }
}
