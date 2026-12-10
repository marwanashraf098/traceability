package com.traceability.admin.actions;

import org.jobrunr.jobs.annotations.Job;
import org.jobrunr.jobs.annotations.Recurring;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.flyway.FlywayDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.util.List;
import java.util.UUID;

/**
 * Super admin A4a (D6) — purge backups are kept 30 days. Daily 04:40 Africa/Cairo on the owner pool (the backup table
 * is owner-only: no grant to traced_admin or app_user): deletes {@code ops_backup.tenant_purge_rows} older than 30
 * days in batches, then stamps each run's {@code backup_deleted_at} (shown as "backup deleted on …").
 */
@Component
@ConditionalOnProperty(name = "org.jobrunr.background-job-server.enabled", havingValue = "true", matchIfMissing = true)
public class TenantPurgeBackupCleanupJob {

    private static final Logger log = LoggerFactory.getLogger(TenantPurgeBackupCleanupJob.class);
    static final int BATCH = 5000;

    private final JdbcTemplate owner;

    public TenantPurgeBackupCleanupJob(@FlywayDataSource DataSource ownerDs) {
        this.owner = new JdbcTemplate(ownerDs);
    }

    @Recurring(id = "tenant-purge-backup-cleanup", cron = "40 4 * * *", zoneId = "Africa/Cairo")
    @Job(name = "Delete purge backups older than 30 days", retries = 1)
    public void run() {
        int rows = cleanup(30);
        if (rows > 0) log.info("purge backup cleanup: {} row(s) deleted", rows);
    }

    /** Returns the number of backup rows deleted. Each batch is its own short statement. */
    public int cleanup(int days) {
        List<UUID> runs = owner.queryForList("""
                SELECT DISTINCT run_id FROM ops_backup.tenant_purge_rows
                 WHERE backed_up_at < now() - make_interval(days => ?)""", UUID.class, days);
        int total = 0;
        for (UUID run : runs) {
            int n;
            do {
                n = owner.update("""
                        DELETE FROM ops_backup.tenant_purge_rows WHERE id IN (
                          SELECT id FROM ops_backup.tenant_purge_rows WHERE run_id = ? LIMIT ?)""", run, BATCH);
                total += n;
            } while (n == BATCH);
            owner.update("UPDATE admin_action_runs SET backup_deleted_at = now() WHERE id = ? AND backup_deleted_at IS NULL",
                    run);
        }
        return total;
    }
}
