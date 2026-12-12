package com.traceability.admin.actions;

import com.traceability.admin.AdminAuthController;
import com.traceability.admin.AdminEndpoints;
import com.traceability.admin.AdminException;
import com.traceability.admin.AdminPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Super admin A4a — the Actions page and the purge wizard. Full sessions only (nothing here is in
 * {@link AdminEndpoints}); writes go through AdminHostFilter's Origin + X-Admin-CSRF check. Only the registered
 * {@link ActionKind}s exist — there is no endpoint that runs anything else.
 */
@RestController
@RequestMapping(AdminEndpoints.BASE + "/actions")
public class AdminActionsController {

    static final Duration BACKUP_KEPT = Duration.ofDays(30);

    private final AdminActionsService actions;

    public AdminActionsController(AdminActionsService actions) {
        this.actions = actions;
    }

    @GetMapping
    public Map<String, Object> list(@RequestParam(required = false) String kind,
                                    @RequestParam(required = false) String status,
                                    @RequestParam(required = false) UUID tenantId,
                                    @RequestParam(defaultValue = "100") int limit) {
        ActionKind k = kind == null || kind.isBlank() ? null : kindOf(kind);
        String s = status == null || status.isBlank() ? null : status;
        if (s != null && !List.of("draft", "confirmed", "executing", "done", "failed", "cancelled", "expired").contains(s)) {
            throw AdminException.badRequest("BAD_STATUS", "Unknown status.");
        }
        return Map.of("runs", actions.list(k, s, tenantId, limit).stream().map(r -> json(r, false)).toList());
    }

    @GetMapping("/{id}")
    public Map<String, Object> get(@PathVariable UUID id) {
        return json(actions.get(id), true);
    }

    @GetMapping("/find")
    public Map<String, Object> find(@AuthenticationPrincipal AdminPrincipal p, @RequestParam(required = false) String q,
                                    HttpServletRequest req) {
        return actions.find(p, q, AdminAuthController.client(req));
    }

    @GetMapping("/preview")
    public Map<String, Object> preview(@RequestParam String kind, @RequestParam UUID tenantId,
                                       @RequestParam(required = false) Integer days,
                                       @RequestParam(required = false) String planCode,
                                       @RequestParam(required = false) String interval,
                                       @RequestParam(required = false) String receiptId) {
        return actions.preview(kindOf(kind), tenantId, params(days, planCode, interval, receiptId));
    }

    /** A5b billing kinds carry their parameters (days / planCode + interval / receiptId); A4a kinds ignore them. */
    public record CreateBody(String kind, UUID tenantId, Boolean releaseTrialClaim, Integer days, String planCode,
                             String interval, String receiptId) {}

    private static Map<String, Object> params(Integer days, String planCode, String interval, String receiptId) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (days != null) m.put("days", days);
        if (planCode != null) m.put("planCode", planCode);
        if (interval != null) m.put("interval", interval);
        if (receiptId != null) m.put("receiptId", receiptId);
        return m;
    }

    @PostMapping
    public Map<String, Object> create(@AuthenticationPrincipal AdminPrincipal p,
                                      @RequestBody(required = false) CreateBody body, HttpServletRequest req) {
        if (body == null || body.kind() == null || body.tenantId() == null) {
            throw AdminException.badRequest("BAD_REQUEST", "Choose an action and a merchant.");
        }
        return json(actions.createDraft(p, kindOf(body.kind()), body.tenantId(),
                Boolean.TRUE.equals(body.releaseTrialClaim()),
                params(body.days(), body.planCode(), body.interval(), body.receiptId()),
                AdminAuthController.client(req)), true);
    }

    @PostMapping("/{id}/confirm")
    public Map<String, Object> confirm(@AuthenticationPrincipal AdminPrincipal p, @PathVariable UUID id,
                                       @RequestBody(required = false) AdminActionsService.Confirm body,
                                       HttpServletRequest req) {
        return json(actions.confirmAndExecute(p, id, body, AdminAuthController.client(req)), true);
    }

    @PostMapping("/{id}/cancel")
    public Map<String, Object> cancel(@AuthenticationPrincipal AdminPrincipal p, @PathVariable UUID id,
                                      HttpServletRequest req) {
        return json(actions.cancel(p, id, AdminAuthController.client(req)), true);
    }

    private static ActionKind kindOf(String w) {
        return ActionKind.fromWire(w).orElseThrow(() -> AdminException.badRequest("UNKNOWN_ACTION", "Unknown action."));
    }

    static Map<String, Object> json(AdminActionRuns.Run r, boolean detail) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.id());
        m.put("kind", r.kind().wire);
        m.put("kindLabel", r.kind().label);
        m.put("billing", r.kind().billing);
        m.put("typedName", r.kind().typedName);
        m.put("tenantId", r.tenantId());
        m.put("tenantName", r.tenantLabel());
        m.put("status", r.status());
        m.put("createdBy", r.createdByEmail());
        m.put("createdAt", r.createdAt());
        m.put("confirmedBy", r.confirmedByEmail());
        m.put("confirmedAt", r.confirmedAt());
        m.put("executedAt", r.executedAt());
        m.put("endedAt", r.endedAt());
        m.put("error", r.error());
        if (r.kind() == ActionKind.PURGE && r.executedAt() != null) {
            m.put("backupDeletedAt", r.backupDeletedAt());
            m.put("backupKeptUntil", r.backupDeletedAt() == null ? r.executedAt().plus(BACKUP_KEPT) : null);
        }
        if (detail) {
            m.put("params", r.params());
            m.put("dryRun", r.dryRun());
            m.put("result", r.result());
        } else if (r.result() != null && r.result().get("total_rows") != null) {
            m.put("totalRows", r.result().get("total_rows"));
        }
        return m;
    }
}
