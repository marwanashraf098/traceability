package com.traceability.admin.actions;

import com.traceability.admin.AdminAudit;
import com.traceability.admin.AdminException;
import com.traceability.admin.AdminLoginService.Client;
import com.traceability.admin.AdminPrincipal;
import com.traceability.admin.AdminSessions;
import com.traceability.admin.merchants.MerchantsService;
import com.traceability.admin.search.AdminResolver;
import com.traceability.admin.search.IdentifierDetector;
import com.traceability.admin.search.IdentifierDetector.Interpretation;
import com.traceability.admin.search.IdentifierDetector.Kind;
import com.traceability.admin.search.SearchTermHasher;
import com.traceability.admin.snapshot.TenantDirectory;
import com.traceability.billing.BillingActor;
import com.traceability.billing.onbehalf.BillingOnBehalf;
import com.traceability.billing.onbehalf.OnBehalfRefused;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.sql.SQLException;
import java.text.Normalizer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Super admin A4a — the action framework. Choose an action → its dry run (hatch #20's preview, frozen with its hash
 * in the draft) → confirm (a passkey step-up within 5 minutes AND the merchant's name typed) → executed at once by
 * hatch #20, which re-checks every condition itself: the run, the step-up from the session row, the 10-minute window,
 * the dry run's hash and every release check. Every state change writes one {@code admin_audit_log} row (ids and
 * codes only); every executed or failed run is e-mailed to all active founders ({@link ActionNotices}).
 */
@Service
public class AdminActionsService {

    private static final Logger log = LoggerFactory.getLogger(AdminActionsService.class);
    private static final Pattern HATCH_CODE = Pattern.compile("A4A_[A-Z_]+(?::[a-z_]+)?");
    private static final Set<Kind> FIND_KINDS = Set.of(Kind.UUID, Kind.EMAIL, Kind.SHOP_DOMAIN, Kind.TENANT_NAME);

    private final AdminActionRuns runs;
    private final AdminSessions sessions;
    private final AdminAudit audit;
    private final AdminResolver resolver;
    private final SearchTermHasher hasher;
    private final MerchantsService merchants;
    private final TenantDirectory directory;
    private final ActionNotices notices;
    private final BillingOnBehalf billing;

    public AdminActionsService(AdminActionRuns runs, AdminSessions sessions, AdminAudit audit, AdminResolver resolver,
                               SearchTermHasher hasher, MerchantsService merchants, TenantDirectory directory,
                               ActionNotices notices, BillingOnBehalf billing) {
        this.billing = billing;
        this.runs = runs;
        this.sessions = sessions;
        this.audit = audit;
        this.resolver = resolver;
        this.hasher = hasher;
        this.merchants = merchants;
        this.directory = directory;
        this.notices = notices;
    }

    // ── find (purge wizard step 1) ──────────────────────────────────────────────────────────────────────────────

    /**
     * Accounts matching a tenant id, an owner / team email, a shop domain or a merchant name, with the Merchants
     * page's duplicate hints. Audited like a search (an email only as its HMAC).
     */
    public Map<String, Object> find(AdminPrincipal p, String q, Client client) {
        String text = q == null ? "" : q.strip();
        if (text.isEmpty()) throw AdminException.badRequest("EMPTY_QUERY", "Type a merchant id, email or shop domain.");
        if (text.length() > IdentifierDetector.MAX_LENGTH) {
            throw AdminException.badRequest("QUERY_TOO_LONG", "That's too long to be an identifier.");
        }
        List<Interpretation> interps = new ArrayList<>(IdentifierDetector.detect(text).stream()
                .filter(i -> FIND_KINDS.contains(i.kind())).toList());
        // A bare word also reads as a shop handle (and detect() stops there) — the finder always tries the name too.
        boolean named = interps.stream().anyMatch(i -> i.kind() == Kind.TENANT_NAME);
        if (!named && text.indexOf('@') < 0 && text.codePoints().anyMatch(Character::isLetter)
                && text.length() >= 2 && text.length() <= 100) {
            interps.add(new Interpretation(Kind.TENANT_NAME,
                    text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")));
        }
        Interpretation personal = interps.stream().filter(i -> i.kind().personal()).findFirst().orElse(null);
        if (personal != null && !hasher.configured()) {
            throw new AdminException(HttpStatus.SERVICE_UNAVAILABLE, "ADMIN_SEARCH_NOT_CONFIGURED",
                    "Search isn't set up on this server yet (ADMIN_AUDIT_PEPPER).");
        }
        Map<UUID, Map<String, Object>> found = new LinkedHashMap<>();
        for (Interpretation i : interps) {
            for (AdminResolver.Hit h : resolver.resolve(i)) {
                Map<String, Object> m = found.computeIfAbsent(h.tenantId(), k -> {
                    Map<String, Object> x = new LinkedHashMap<>();
                    x.put("tenantId", h.tenantId());
                    x.put("tenantName", h.tenantName());
                    x.put("matchedAs", new LinkedHashSet<String>());
                    return x;
                });
                @SuppressWarnings("unchecked") Set<String> as = (Set<String>) m.get("matchedAs");
                as.add(h.label());
            }
        }
        Map<UUID, Map<String, Object>> cards = merchants.cards(found.keySet());
        List<Map<String, Object>> rows = new ArrayList<>();
        for (var e : found.entrySet()) {
            Map<String, Object> row = e.getValue();
            row.put("matchedAs", new ArrayList<>((Set<?>) row.get("matchedAs")));
            Map<String, Object> card = cards.get(e.getKey());
            if (card != null) row.putAll(card);
            rows.add(row);
        }
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("types", interps.stream().map(i -> i.kind().wire).toList());
        d.put("matches", rows.size());
        if (personal != null) d.put("termHash", hasher.hash(personal.kind().wire, personal.value()));
        else d.put("term", text);
        audit.record(p.adminUserId(), "action_find", client.ip(), client.userAgent(), d);
        return Map.of("accounts", rows);
    }

    // ── preview / draft ─────────────────────────────────────────────────────────────────────────────────────────

    public Map<String, Object> preview(ActionKind kind, UUID tenantId) {
        return preview(kind, tenantId, Map.of());
    }

    /** A4a kinds: hatch #20's preview. A5b billing kinds: billing's dry run (may carry a {@code refusal}). */
    public Map<String, Object> preview(ActionKind kind, UUID tenantId, Map<String, Object> params) {
        Map<String, Object> pv = kind.billing ? billingPreview(kind, tenantId, params)
                : runs.preview(kind, tenantId).orElseThrow(AdminException::notFound);
        Map<String, Object> out = new LinkedHashMap<>(pv);
        runs.list(null, null, tenantId, 20).stream()
                .filter(r -> List.of("draft", "confirmed", "executing").contains(r.status())).findFirst()
                .ifPresent(r -> out.put("liveRunId", r.id()));
        return out;
    }

    /** A draft with its dry run frozen. Refused (409, with the preview) while any release check fails. */
    public AdminActionRuns.Run createDraft(AdminPrincipal p, ActionKind kind, UUID tenantId, boolean releaseTrialClaim,
                                           Client client) {
        return createDraft(p, kind, tenantId, releaseTrialClaim, Map.of(), client);
    }

    public AdminActionRuns.Run createDraft(AdminPrincipal p, ActionKind kind, UUID tenantId, boolean releaseTrialClaim,
                                           Map<String, Object> billingParams, Client client) {
        if (kind.billing) return createBillingDraft(p, kind, tenantId, billingParams, client);
        Map<String, Object> params = new LinkedHashMap<>();
        if (kind == ActionKind.PURGE) params.put("release_trial_claim", releaseTrialClaim);
        java.util.Optional<UUID> id;
        try {
            id = runs.insertDraft(kind, tenantId, params, p.adminUserId());
        } catch (DuplicateKeyException e) {
            throw AdminException.conflict("RUN_IN_PROGRESS",
                    "Another action for this merchant is open. Finish or cancel it first.");
        }
        if (id.isEmpty()) {
            if (runs.preview(kind, tenantId).isEmpty()) throw AdminException.notFound();
            throw AdminException.conflict("RELEASE_CHECKS_FAILED",
                    "Not every check passes yet. Review the checks and try again.");
        }
        AdminActionRuns.Run r = runs.find(id.get()).orElseThrow();
        audit(p, "action_draft", r, client, Map.of());
        return r;
    }

    // ── confirm + execute ───────────────────────────────────────────────────────────────────────────────────────

    public record Confirm(String typedName) {}

    /**
     * Confirms a draft (passkey step-up within 5 min + the merchant's name typed exactly) and executes it at once.
     * The hatch re-checks the step-up from the session row and the dry run's hash; any refusal ends the run as failed
     * (or expired) with a code.
     */
    public AdminActionRuns.Run confirmAndExecute(AdminPrincipal p, UUID runId, Confirm body, Client client) {
        AdminActionRuns.Run r = runs.find(runId).orElseThrow(AdminException::notFound);
        if (!"draft".equals(r.status()) && !"confirmed".equals(r.status())) {
            throw AdminException.conflict("RUN_NOT_OPEN", "This action already ended (" + r.status() + ").");
        }
        if (!p.steppedUp(Instant.now())) throw AdminException.stepUpRequired();
        byte[] cred = sessions.stepUpCredential(p.sessionId());
        if (cred == null) throw AdminException.stepUpRequired();
        if (r.kind().typedName && !nameMatches(body == null ? null : body.typedName(), r.tenantLabel())) {
            audit(p, "action_confirm_refused", r, client, Map.of("reason", "typed_name"));
            throw AdminException.badRequest("TYPED_NAME_MISMATCH",
                    "Type the merchant's name exactly as shown to confirm.");
        }
        if ("draft".equals(r.status())) {
            if (!runs.confirm(runId, p.adminUserId(), p.sessionId(), cred)) {
                throw AdminException.conflict("RUN_NOT_OPEN", "This action changed meanwhile. Reload it.");
            }
            audit(p, "action_confirm", r, client, Map.of());
        }
        return r.kind().billing ? executeBilling(p, runId, client) : execute(p, runId, client);
    }

    // ── A5b — billing kinds ─────────────────────────────────────────────────────────────────────────────────────

    /** Allowed parameters per billing kind (anything else is refused before billing sees it). */
    static Map<String, Object> billingParams(ActionKind kind, Map<String, Object> in) {
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Object> src = in == null ? Map.of() : in;
        switch (kind) {
            case TRIAL_EXTEND -> {
                Object d = src.get("days");
                int days;
                try {
                    days = d instanceof Number n ? n.intValue() : Integer.parseInt(String.valueOf(d));
                } catch (NumberFormatException e) {
                    throw AdminException.badRequest("BAD_PARAMS", "Choose 1 to 30 days.");
                }
                if (days < 1 || days > 30) throw AdminException.badRequest("BAD_PARAMS", "Choose 1 to 30 days.");
                out.put("days", days);
            }
            case PLAN_DOWNGRADE -> {
                Object plan = src.get("planCode");
                Object interval = src.get("interval");
                if (!(plan instanceof String ps) || !List.of("plus", "pro", "max").contains(ps)
                        || !(interval instanceof String is) || !List.of("month", "year").contains(is)) {
                    throw AdminException.badRequest("BAD_PARAMS", "Choose a plan and an interval.");
                }
                out.put("planCode", ps);
                out.put("interval", is);
            }
            case RECEIPT_COPY -> {
                try {
                    out.put("receiptId", UUID.fromString(String.valueOf(src.get("receiptId"))).toString());
                } catch (IllegalArgumentException e) {
                    throw AdminException.badRequest("BAD_PARAMS", "Choose a receipt.");
                }
            }
            default -> { }
        }
        return out;
    }

    private Map<String, Object> billingPreview(ActionKind kind, UUID tenantId, Map<String, Object> params) {
        Map<String, Object> pv = billing.preview(kind.wire, tenantId, billingParams(kind, params));
        if (!Boolean.TRUE.equals(pv.get("found"))) throw AdminException.notFound();
        return pv;
    }

    private AdminActionRuns.Run createBillingDraft(AdminPrincipal p, ActionKind kind, UUID tenantId,
                                                   Map<String, Object> in, Client client) {
        Map<String, Object> params = billingParams(kind, in);
        Map<String, Object> pv = billingPreview(kind, tenantId, params);
        if (pv.get("refusal") instanceof Map<?, ?> ref) {
            throw AdminException.conflict(String.valueOf(ref.get("code")), String.valueOf(ref.get("message")));
        }
        UUID id;
        try {
            @SuppressWarnings("unchecked") Map<String, Object> tenant = (Map<String, Object>) pv.get("tenant");
            id = runs.insertBillingDraft(kind, tenantId, String.valueOf(tenant.get("name")), params, p.adminUserId(), pv);
        } catch (DuplicateKeyException e) {
            throw AdminException.conflict("RUN_IN_PROGRESS",
                    "Another action for this merchant is open. Finish or cancel it first.");
        }
        AdminActionRuns.Run r = runs.find(id).orElseThrow();
        audit(p, "action_draft", r, client, Map.of());
        return r;
    }

    /**
     * Executes a confirmed billing run in Java: the confirmation must be < 10 min old; billing's dry run is re-run and
     * must hash exactly like the frozen one; confirmed → executing (committed); billing applies it in its own
     * transaction (idempotent on the run id); executing → done with before / after, or failed with billing's code.
     */
    private AdminActionRuns.Run executeBilling(AdminPrincipal p, UUID runId, Client client) {
        AdminActionRuns.Run r = runs.find(runId).orElseThrow(AdminException::notFound);
        if (r.confirmedAt() == null || r.confirmedAt().isBefore(Instant.now().minusSeconds(600))) {
            runs.expire(runId);
            audit(p, "action_expired", r, client, Map.of());
            throw refusal("A4A_RUN_EXPIRED");
        }
        Map<String, Object> fresh;
        try {
            fresh = billing.preview(r.kind().wire, r.tenantId(), r.params());
        } catch (RuntimeException e) {
            fresh = null;
        }
        String code = null;
        if (fresh == null || !Boolean.TRUE.equals(fresh.get("found"))) code = "A5B_TENANT_NOT_FOUND";
        else if (fresh.get("refusal") instanceof Map<?, ?> ref) code = "A5B_REFUSED:" + ref.get("code");
        else if (!runs.hashOf(fresh).equals(r.dryRunHash())) code = "A4A_DRY_RUN_CHANGED";
        if (code != null) {
            boolean ended = runs.fail(runId, code);
            audit(p, "action_failed", r, client, Map.of("code", code, "ended", ended));
            notices.nudge();
            if (code.startsWith("A5B_REFUSED:") && fresh.get("refusal") instanceof Map<?, ?> ref) {
                throw AdminException.conflict(String.valueOf(ref.get("code")), String.valueOf(ref.get("message")));
            }
            throw refusal(code.startsWith("A5B_") ? "A4A_DRY_RUN_CHANGED" : code);
        }
        if (!runs.markExecuting(runId)) {
            throw AdminException.conflict("RUN_NOT_OPEN", "This action changed meanwhile. Reload it.");
        }
        Map<String, Object> result;
        try {
            result = billing.apply(r.kind().wire, r.tenantId(), r.params(),
                    BillingActor.admin(p.adminUserId(), runId));
        } catch (OnBehalfRefused e) {
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("refusal", Map.of("code", e.code(), "message", e.getMessage()));
            runs.failExecuting(runId, "A5B_REFUSED:" + e.code(), res);
            audit(p, "action_failed", r, client, Map.of("code", "A5B_REFUSED:" + e.code()));
            notices.nudge();
            throw AdminException.conflict(e.code(), e.getMessage());
        } catch (RuntimeException e) {
            // Unknown: did billing commit before the failure? Its ledger row with this run id answers.
            boolean applied;
            try {
                applied = billing.applied(r.tenantId(), runId);
            } catch (RuntimeException ignored) {
                applied = false;
                log.warn("admin billing action {} kind={}: apply failed and the check failed too ({}) — left executing",
                        runId, r.kind().wire, e.getClass().getSimpleName());
                throw new AdminException(HttpStatus.INTERNAL_SERVER_ERROR, "A5B_UNKNOWN",
                        "It failed and we couldn't confirm whether it applied — it will be settled automatically.");
            }
            String c = "A5B_ERROR:" + e.getClass().getSimpleName();
            if (applied) {
                runs.markDone(runId, Map.of("outcome", "applied", "note", "applied; the confirmation step failed"));
                audit(p, "action_done", runs.find(runId).orElseThrow(), client, Map.of("note", "applied_after_error"));
            } else {
                runs.failExecuting(runId, c, null);
                audit(p, "action_failed", r, client, Map.of("code", c));
            }
            notices.nudge();
            log.warn("admin billing action {} kind={} tenant={} error={} applied={}", runId, r.kind().wire, r.tenantId(),
                    e.getClass().getSimpleName(), applied);
            if (applied) return runs.find(runId).orElseThrow();
            throw new AdminException(HttpStatus.INTERNAL_SERVER_ERROR, "A5B_FAILED",
                    "It failed and nothing changed (" + c + ").");
        }
        runs.markDone(runId, result);
        AdminActionRuns.Run done = runs.find(runId).orElseThrow();
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("outcome", result.get("outcome"));
        d.put("before", result.get("before"));
        d.put("after", result.get("after"));
        audit(p, "action_done", done, client, d);
        notices.nudge();
        return done;
    }

    /** Billing runs left 'executing' (a crash between billing's commit and the record): settled from billing's ledger. */
    public int settleStuckBillingRuns() {
        int n = 0;
        for (AdminActionRuns.Run r : runs.stuckBillingRuns()) {
            try {
                boolean applied = billing.applied(r.tenantId(), r.id());
                boolean ended = applied
                        ? runs.markDone(r.id(), Map.of("outcome", "applied", "note", "settled by the sweep"))
                        : runs.failExecuting(r.id(), "A5B_NOT_APPLIED", null);
                if (ended) {
                    audit.record(null, applied ? "action_done" : "action_failed", null, null,
                            details(r, Map.of("by", "sweep", "applied", applied)));
                    n++;
                }
            } catch (RuntimeException e) {
                log.warn("admin billing action sweep: run {} not settled ({})", r.id(), e.getClass().getSimpleName());
            }
        }
        if (n > 0) notices.nudge();
        return n;
    }

    private AdminActionRuns.Run execute(AdminPrincipal p, UUID runId, Client client) {
        AdminActionRuns.Run r = runs.find(runId).orElseThrow(AdminException::notFound);
        try {
            Map<String, Object> result = runs.execute(runId, r.tenantId(), r.kind());
            AdminActionRuns.Run done = runs.find(runId).orElseThrow();
            Map<String, Object> d = new LinkedHashMap<>();
            if (result.get("total_rows") != null) d.put("totalRows", result.get("total_rows"));
            if (result.get("elapsed_ms") != null) d.put("elapsedMs", result.get("elapsed_ms"));
            audit(p, "action_done", done, client, d);
            if (r.kind() == ActionKind.PURGE) directory.remove(r.tenantId());
            notices.nudge();
            return done;
        } catch (DataAccessException e) {
            String code = code(e);
            boolean expired = code.equals("A4A_RUN_EXPIRED");
            boolean ended = expired ? runs.expire(runId) : runs.fail(runId, code);
            log.warn("admin action {} kind={} tenant={} refused/failed code={}", runId, r.kind().wire, r.tenantId(), code);
            audit(p, expired ? "action_expired" : "action_failed", r, client, Map.of("code", code, "ended", ended));
            if (!expired) notices.nudge();
            throw refusal(code);
        }
    }

    public AdminActionRuns.Run cancel(AdminPrincipal p, UUID runId, Client client) {
        AdminActionRuns.Run r = runs.find(runId).orElseThrow(AdminException::notFound);
        if (!runs.cancel(runId)) throw AdminException.conflict("RUN_NOT_OPEN", "This action already ended.");
        audit(p, "action_cancel", r, client, Map.of());
        return runs.find(runId).orElseThrow();
    }

    /** Confirmed runs not executed within 10 minutes (and drafts left for an hour) end as expired. */
    public int expireStale() {
        int n = 0;
        for (UUID id : runs.stale()) {
            AdminActionRuns.Run r = runs.find(id).orElse(null);
            if (r == null || !runs.expire(id)) continue;
            audit.record(null, "action_expired", null, null, details(r, Map.of("by", "sweep")));
            n++;
        }
        return n;
    }

    // ── reads ───────────────────────────────────────────────────────────────────────────────────────────────────

    public List<AdminActionRuns.Run> list(ActionKind kind, String status, UUID tenantId, int limit) {
        return runs.list(kind, status, tenantId, Math.max(1, Math.min(limit, 200)));
    }

    public AdminActionRuns.Run get(UUID id) {
        return runs.find(id).orElseThrow(AdminException::notFound);
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────────────────

    /** Exactly the shown name: trimmed, Unicode-normalised, inner whitespace collapsed — case and spelling count. */
    static boolean nameMatches(String typed, String name) {
        if (typed == null || name == null) return false;
        return norm(typed).equals(norm(name)) && !norm(name).isEmpty();
    }

    private static String norm(String s) {
        return Normalizer.normalize(s, Normalizer.Form.NFC).strip().replaceAll("\\s+", " ");
    }

    /** The hatch's code (A4A_…), else the SQLSTATE — never a database message. */
    static String code(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t.getMessage() != null) {
                Matcher m = HATCH_CODE.matcher(t.getMessage());
                if (m.find()) return m.group();
            }
        }
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException s && s.getSQLState() != null) return "SQLSTATE_" + s.getSQLState();
        }
        return e.getClass().getSimpleName();
    }

    static AdminException refusal(String code) {
        String base = code.contains(":") ? code.substring(0, code.indexOf(':')) : code;
        return switch (base) {
            case "A4A_DRY_RUN_CHANGED" -> AdminException.conflict(base,
                    "The data changed since the dry run — review again.");
            case "A4A_RUN_EXPIRED" -> AdminException.conflict(base,
                    "This confirmation is more than 10 minutes old. Start again.");
            case "A4A_STEP_UP_REQUIRED" -> AdminException.stepUpRequired();
            case "A4A_RELEASE_CHECK_FAILED" -> AdminException.conflict(base,
                    "A check no longer passes (" + code.substring(code.indexOf(':') + 1) + "). Review again.");
            case "A4A_RUN_NOT_CONFIRMED", "A4A_RUN_NOT_FOUND", "A4A_WRONG_TENANT", "A4A_WRONG_KIND" ->
                    AdminException.conflict(base, "This action can't run any more.");
            case "SQLSTATE_55P03" -> AdminException.conflict("A4A_BUSY",
                    "The merchant's data is busy right now. Nothing changed — try again in a minute.");
            case "SQLSTATE_57014" -> AdminException.conflict("A4A_TIMEOUT",
                    "It took too long and was rolled back. Nothing changed — use the manual script.");
            default -> new AdminException(HttpStatus.INTERNAL_SERVER_ERROR, "A4A_FAILED",
                    "It failed and was rolled back — nothing changed (" + code + ").");
        };
    }

    private void audit(AdminPrincipal p, String action, AdminActionRuns.Run r, Client client, Map<String, ?> extra) {
        audit.record(p.adminUserId(), action, client.ip(), client.userAgent(), details(r, extra));
    }

    private static Map<String, Object> details(AdminActionRuns.Run r, Map<String, ?> extra) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("runId", r.id());
        d.put("kind", r.kind().wire);
        d.put("tenantId", r.tenantId());
        d.putAll(extra);
        return d;
    }
}
