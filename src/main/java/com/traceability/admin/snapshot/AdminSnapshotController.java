package com.traceability.admin.snapshot;

import com.traceability.admin.AdminAudit;
import com.traceability.admin.AdminAuthController;
import com.traceability.admin.AdminEndpoints;
import com.traceability.admin.AdminException;
import com.traceability.admin.AdminPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Super admin A3p — the snapshot's status and "Refresh now". Full sessions only (not listed in {@link AdminEndpoints});
 * the two POSTs are writes (Origin + X-Admin-CSRF, {@code AdminHostFilter}). Each refresh is audited
 * {@code snapshot_refresh} with the scope and the tenant id — nothing else.
 * <ul>
 *   <li>{@code GET /snapshot/{tenantId}} — when that merchant's snapshot was computed, its tier.</li>
 *   <li>{@code POST /snapshot/{tenantId}/refresh} — recompute that one merchant now, inline.</li>
 *   <li>{@code POST /snapshot/refresh} — queue a forced run of every merchant; at most one per 2 minutes across all
 *       founders, else 429 {@code REFRESH_RATE_LIMITED}.</li>
 * </ul>
 */
@RestController
@RequestMapping(AdminEndpoints.BASE + "/snapshot")
public class AdminSnapshotController {

    private final TenantSnapshots snapshots;
    private final AdminSnapshotJob job;
    private final AdminAudit audit;
    private final SnapshotRefreshLimiter limiter = new SnapshotRefreshLimiter(Clock.systemUTC());

    public AdminSnapshotController(TenantSnapshots snapshots, AdminSnapshotJob job, AdminAudit audit) {
        this.snapshots = snapshots;
        this.job = job;
        this.audit = audit;
    }

    @GetMapping("/{tenantId}")
    public Map<String, Object> status(@PathVariable String tenantId) {
        return json(snapshots.one(id(tenantId)));
    }

    @PostMapping("/{tenantId}/refresh")
    public Map<String, Object> refreshOne(@AuthenticationPrincipal AdminPrincipal p, HttpServletRequest req,
                                          @PathVariable String tenantId) {
        UUID id = id(tenantId);
        TenantSnapshots.Row r = snapshots.refreshOne(id);
        if (r == null) throw AdminException.notFound();
        var client = AdminAuthController.client(req);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("scope", "tenant");
        d.put("tenant", id.toString());
        audit.record(p.adminUserId(), "snapshot_refresh", client.ip(), client.userAgent(), d);
        return json(r);
    }

    @PostMapping("/refresh")
    public ResponseEntity<Map<String, Object>> refreshAll(@AuthenticationPrincipal AdminPrincipal p,
                                                          HttpServletRequest req) {
        long wait = limiter.tryAcquire();
        if (wait > 0) {
            throw new AdminException(HttpStatus.TOO_MANY_REQUESTS, "REFRESH_RATE_LIMITED",
                    "Every merchant was refreshed less than 2 minutes ago. Try again in " + wait + " s.");
        }
        job.enqueueFull();
        var client = AdminAuthController.client(req);
        audit.record(p.adminUserId(), "snapshot_refresh", client.ip(), client.userAgent(), Map.of("scope", "all"));
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(Map.of("queued", true));
    }

    static Map<String, Object> json(TenantSnapshots.Row r) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (r == null || r.computedAt() == null) {
            m.put("computing", true);
            return m;
        }
        m.put("computedAt", r.computedAt().toString());
        m.put("minutesAgo", Duration.between(r.computedAt(), Instant.now()).toMinutes());
        m.put("tier", r.tier().wire());
        if (r.error() != null) m.put("partlyUnavailable", true);
        return m;
    }

    private static UUID id(String s) {
        try {
            return UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            throw AdminException.badRequest("BAD_MERCHANT_ID", "Not a merchant id.");
        }
    }
}
