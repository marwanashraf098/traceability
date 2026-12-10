package com.traceability.account;

import com.traceability.review.ReviewCapabilities;
import com.traceability.tenancy.TenantContext;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;

/**
 * FR-2.2: User CRUD — create, update role/name, deactivate.
 *
 * Rules enforced:
 *   - Manager cannot create or modify an Owner.
 *   - Deactivate only — no hard delete (custody history references users).
 *   - Deactivated users are excluded from auth_lookup_user (active = true filter in V1).
 *   - Workers get a PIN; non-Workers get a password.
 *   - Every mutation writes to audit_log.
 */
@Service
public class UserService {

    private final JdbcTemplate    jdbc;
    private final PasswordEncoder encoder;
    private final AuditService    audit;

    public UserService(JdbcTemplate jdbc, PasswordEncoder encoder, AuditService audit) {
        this.jdbc        = jdbc;
        this.encoder     = encoder;
        this.audit       = audit;
    }

    /** Kashier S4 — /me's {@code billing} key. Optional: a hand-built UserService (tests) has none → never sent. */
    private com.traceability.billing.BillingRollout billingRollout;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setBillingRollout(com.traceability.billing.BillingRollout billingRollout) {
        this.billingRollout = billingRollout;
    }

    /** Kashier S6a — /me's {@code billingNotice} key (past_due owner bar). Optional like billingRollout. */
    private com.traceability.billing.recovery.BillingPastDueNotice billingPastDueNotice;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setBillingPastDueNotice(com.traceability.billing.recovery.BillingPastDueNotice billingPastDueNotice) {
        this.billingPastDueNotice = billingPastDueNotice;
    }

    /** Kashier S6b — the user-limit check and /me's plan keys. Optional like billingRollout. */
    private com.traceability.billing.entitlements.EntitlementGuard entitlementGuard;
    private com.traceability.billing.entitlements.PlanLimitNotices planLimitNotices;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setEntitlementGuard(com.traceability.billing.entitlements.EntitlementGuard entitlementGuard) {
        this.entitlementGuard = entitlementGuard;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPlanLimitNotices(com.traceability.billing.entitlements.PlanLimitNotices planLimitNotices) {
        this.planLimitNotices = planLimitNotices;
    }

    /** Paid plans announcement — /me's {@code paidPlansAnnouncement} key. Optional like billingRollout. */
    private com.traceability.billing.PaidPlansAnnouncement paidPlansAnnouncement;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPaidPlansAnnouncement(com.traceability.billing.PaidPlansAnnouncement paidPlansAnnouncement) {
        this.paidPlansAnnouncement = paidPlansAnnouncement;
    }

    /** Paid-start day (2026-12-09) — /me's {@code paidStartDay} key. Optional like billingRollout. */
    private com.traceability.billing.PaidStartDay paidStartDay;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPaidStartDay(com.traceability.billing.PaidStartDay paidStartDay) {
        this.paidStartDay = paidStartDay;
    }

    /** Free plan gate — /me's {@code freeGate} key. Optional like billingRollout. */
    private com.traceability.billing.freegate.FreeGates freeGates;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    void setFreeGates(com.traceability.billing.freegate.FreeGates freeGates) {
        this.freeGates = freeGates;
    }

    /** Kashier S8 — /me's {@code billingTrial} key. Optional like billingRollout. */
    private com.traceability.billing.trial.BillingTrials billingTrials;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setBillingTrials(com.traceability.billing.trial.BillingTrials billingTrials) {
        this.billingTrials = billingTrials;
    }

    // ── List ──────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list() {
        UUID tenantId = TenantContext.require();
        return jdbc.queryForList(
            "SELECT id, name, email, role, active, created_at " +
            "FROM users WHERE tenant_id = ? ORDER BY created_at",
            tenantId);
    }

    // ── Self ──────────────────────────────────────────────────────────────────
    // GET /api/v1/me — belt-and-suspenders tenant_id = ? alongside RLS: userId
    // comes from the caller's own JWT, but a stale/replayed token from a user
    // since moved to another tenant must not resolve to a foreign-tenant row.

    @Transactional(readOnly = true)
    public Map<String, Object> getSelf(UUID userId) {
        UUID tenantId = TenantContext.require();
        Map<String, Object> self = jdbc.query(
            "SELECT name, email, role FROM users WHERE id = ? AND tenant_id = ?",
            rs -> {
                if (!rs.next()) return null;
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("name",  rs.getString("name"));
                row.put("email", rs.getString("email"));
                row.put("role",  rs.getString("role"));
                return row;
            },
            userId, tenantId);
        if (self == null) return null;
        // Review mode S7 — the screens' capabilities (ReviewCapabilities is the one rule).
        self.put("scanHelpers", ReviewCapabilities.scanHelpers(jdbc, tenantId));
        self.put("demoMode",    ReviewCapabilities.demoMode(jdbc, tenantId));
        // Non-Bosta couriers G2 — the store ships with other couriers too (courier-neutral scan texts).
        self.put("genericCourier", com.traceability.courier.GenericShipments.enabled(jdbc, tenantId));
        // Flexible labeling — blank labels / untagged stock (no screen reads it yet).
        self.put("flexibleLabeling", com.traceability.labels.FlexibleLabeling.enabled(jdbc, tenantId));
        // Onboarding gate (V186) — 'shopify' | 'address' | null (SetupStatus is the one rule; demo and
        // review tenants bypass there). Tenant-level, so a manager sees it too (the screen then says
        // it waits for the owner); a worker never does. warehouseAddressNeeded = the soft banner.
        boolean worker = "worker".equals(self.get("role"));
        String setupStep = worker ? null : com.traceability.setup.SetupStatus.step(jdbc, tenantId);
        self.put("setupStep", setupStep);
        self.put("warehouseAddressNeeded",
            !worker && com.traceability.setup.SetupStatus.addressNeeded(jdbc, tenantId, setupStep));
        // Wizard entry — the setup step "What will you use Traced for?": 'ask' while the gate is at Shopify and no
        // intent is stored; the answer ('orders' | 'bazar' | 'both') once it was given on that step (intentFrom
        // 'setup'), so the stepper keeps showing it. Absent otherwise — every other /me is unchanged.
        if (!worker) {
            Map<String, Object> ip = jdbc.queryForMap(
                "SELECT COALESCE(onboarding_prefs->>'intent', '') AS intent, " +
                "       COALESCE(onboarding_prefs->>'" + OnboardingProgressService.INTENT_FROM_KEY + "', '') AS intent_from " +
                "FROM tenants WHERE id = ?", tenantId);
            String intent = (String) ip.get("intent");
            if (intent.isEmpty() && com.traceability.setup.SetupStatus.SHOPIFY.equals(setupStep)) {
                self.put("setupPurpose", "ask");
            } else if ("setup".equals(ip.get("intent_from"))
                    && OnboardingProgressService.SETUP_PURPOSES.contains(intent)) {
                self.put("setupPurpose", intent);
            }
        }
        // Warehouse places S1 — zones / racks / shelves / boxes (Settings › Places).
        // Rollout: placesDormant — on, but no location set up yet (no live shelf or box): the place features stay
        // hidden (Put away, its badge and tile). Only sent with places on, so an off tenant's /me is unchanged.
        boolean places = com.traceability.places.Places.enabled(jdbc, tenantId);
        self.put("places", places);
        if (places) self.put("placesDormant", !com.traceability.places.Places.anySetUp(jdbc, tenantId));
        // Kashier S6b — the plan's keys (PlanLimitNotices.forMe: absent unless refusals / limit notices are on for a
        // billing-on tenant). Bazar POS not in the plan → no Bazar item / wizard, unless a bazar is live (it finishes).
        // Sidebar pieces card (planUsage, owner / manager): same call, same counts as the notice — no second count.
        com.traceability.billing.trial.BillingTrials.Trial barTrial = billingTrials == null ? null
            : billingTrials.barTrial(tenantId);
        com.traceability.billing.entitlements.PlanLimitNotices.Me plan = planLimitNotices == null ? null
            : planLimitNotices.forMe(tenantId, (String) self.get("role"),
                barTrial == null ? null : billingTrials.daysLeft(barTrial));
        if (plan != null && plan.features() != null) {
            self.put(com.traceability.billing.entitlements.PlanLimitNotices.ME_FEATURES_KEY, plan.features());
        }
        if (plan != null && plan.notice() != null) {
            self.put(com.traceability.billing.entitlements.PlanLimitNotices.ME_NOTICE_KEY, plan.notice());
        }
        if (plan != null && plan.usage() != null) {
            self.put(com.traceability.billing.entitlements.PlanLimitNotices.ME_USAGE_KEY, plan.usage());
        }
        boolean bazarInPlan = plan == null || plan.features() == null
            || Boolean.TRUE.equals(plan.features().get("bazarPos"));
        // Bazar POS B6 — the sidebar's Bazar item (bazar) and the phone's landing (bazarLive: the live event the caller's
        // role may sell at). Only sent with bazar on, so an off tenant's /me is unchanged.
        if (com.traceability.bazar.Bazar.enabled(jdbc, tenantId) && (bazarInPlan || plan.bazarAllowed())) {
            self.put("bazar", true);
            Map<String, Object> live = com.traceability.bazar.Bazar.liveFor(jdbc, tenantId, userId, (String) self.get("role"));
            if (live != null) self.put("bazarLive", live);
            // Bazar B9b / wizard entry — the guided bazar setup is on (BazarSetupService's gate = bazar on): the screens
            // may ask /bazar-setup. Owner / manager only. shopifyConnected (a store that isn't disconnected) rides
            // with it: the "Set up from new stock" buttons stay hidden without one.
            if (!"worker".equals(self.get("role")) && bazarInPlan
                    && com.traceability.bazar.BazarSetupService.on(jdbc, tenantId)) {
                self.put("bazarSetup", true);
                self.put("shopifyConnected", Boolean.TRUE.equals(jdbc.queryForObject(
                    "SELECT EXISTS (SELECT 1 FROM stores WHERE tenant_id = ? AND status <> 'disconnected')",
                    Boolean.class, tenantId)));
            }
        }
        // Onboarding O1 (V220) — this user's tours done / pages opened. userId is the JWT's user: on a
        // station tablet that is the PIN-switched-in worker, never the owner who signed the tablet in.
        self.put("uiState", UserUiStateService.read(jdbc, tenantId, userId));
        // Onboarding O5 — the two first-time tours every role takes (pickups, scan returns) start by themselves only
        // while the store has never done that action. Booleans only, for every role (a worker can't read progress);
        // the same rules as progress tasks 'pickup' / 'returns'.
        self.put("hasEverClosedPickup", OnboardingProgressService.everClosedPickup(jdbc, tenantId));
        self.put("hasEverScannedReturn", OnboardingProgressService.everScannedReturn(jdbc, tenantId));
        // Onboarding O2 — the setup intro screen an owner goes to once the gate is done ('courier' | 'ready' |
        // null; OnboardingProgressService.setupIntro is the one rule). Never for a manager or worker.
        self.put("setupIntro", "owner".equals(self.get("role")) && setupStep == null
            ? OnboardingProgressService.setupIntro(jdbc, tenantId) : null);
        // Kashier S4 — Settings › Billing. Owner only, and only while billing is on for this tenant (BillingRollout,
        // this transaction's tenant): sent as true or not at all, so every other /me is unchanged.
        // Billing exemption (TRACED_BILLING_EXEMPT_TENANTS): Settings › Billing shows "complimentary" — owner only.
        if ("owner".equals(self.get("role")) && com.traceability.billing.BillingRollout.exempt(tenantId)) {
            self.put("billingExempt", true);
        }
        if ("owner".equals(self.get("role")) && billingRollout != null && billingRollout.on(tenantId)) {
            self.put("billing", true);
            // Kashier S6a — the past_due bar (absent unless past_due and Pay now is switched on).
            if (billingPastDueNotice != null) {
                Map<String, Object> notice = billingPastDueNotice.forMe(tenantId);
                if (notice != null) self.put(com.traceability.billing.recovery.BillingPastDueNotice.ME_KEY, notice);
            }
        }
        // Kashier S8 — the trial bar ({trialEndsAt, paidStartDate, lastDay, daysLeft, showBar, canChoosePlan}) for the
        // owner / a manager while the tenant's trial runs (BillingTrials is the one rule). While the tenant has such a
        // trial, the paid plans announcement is left out of /me for every role: one bar, never two.
        boolean trialBar = false;
        if (billingTrials != null) {
            trialBar = barTrial != null;
            Map<String, Object> trial = trialBar ? billingTrials.forMe(tenantId, userId, (String) self.get("role")) : null;
            if (trial != null) self.put(com.traceability.billing.trial.BillingTrials.ME_KEY, trial);
        }
        // Paid plans announcement — {paidStartDate, showBar, showPopup, supportContact?} or absent (off, demo / review,
        // date passed): every other /me is unchanged. PaidPlansAnnouncement is the one rule.
        if (paidPlansAnnouncement != null && !trialBar) {
            Map<String, Object> ann = paidPlansAnnouncement.forMe(tenantId, userId, (String) self.get("role"));
            if (ann != null) self.put(com.traceability.billing.PaidPlansAnnouncement.ME_KEY, ann);
        }
        // Paid-start day — {paidStartDate, deadline, deadlineText {en, ar}, canChoosePlan, showPopup} for the owner / a
        // manager of a row-less, billing-on tenant during its paid start day (until 03:00 Cairo the next day); absent
        // otherwise (switch off, subscribed / trialing / Free, demo / review). PaidStartDay is the one rule.
        if (paidStartDay != null) {
            Map<String, Object> day = paidStartDay.forMe(tenantId, userId, (String) self.get("role"));
            if (day != null) self.put(com.traceability.billing.PaidStartDay.ME_KEY, day);
        }
        // Free plan gate — {state: setup | waiting | scheduled, …} while the tenant is gated (owner: setup; manager /
        // worker: waiting) or from the confirm until hide time (owner / manager: scheduled). Absent otherwise (switch
        // off, not on Free, within the Free limits, exempt / demo / review). FreeGates is the one rule.
        if (freeGates != null) {
            Map<String, Object> gate = freeGates.forMe(tenantId, userId, (String) self.get("role"));
            if (gate != null) self.put(com.traceability.billing.freegate.FreeGates.ME_KEY, gate);
        }
        return self;
    }

    // ── Create ────────────────────────────────────────────────────────────────

    @Transactional
    public Map<String, Object> create(UUID actorUserId, String actorRole,
                                      String name, String email,
                                      String role, String password, String pin) {
        UUID tenantId = TenantContext.require();
        validateTargetRoleAccess(actorRole, role, "create");

        // role validation
        if (!Set.of("owner", "manager", "worker").contains(role)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "role must be owner, manager, or worker");
        }

        String passwordHash = null;
        String pinHash      = null;

        if ("worker".equals(role)) {
            if (pin == null || pin.isBlank()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Workers require a PIN");
            }
            pinHash = encoder.encode(pin);
        } else {
            if (password == null || password.isBlank()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Non-worker users require a password");
            }
            if (password.length() < 8) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Password must be at least 8 characters");
            }
            passwordHash = encoder.encode(password);
        }

        // Kashier S6b — only a NEWLY created user counts against the plan's user limit (active users; a station is
        // never a user). Past it → 409 USER_LIMIT_REACHED, nothing created.
        if (entitlementGuard != null) {
            entitlementGuard.checkUsers(tenantId, com.traceability.billing.entitlements.EntitlementGuard.USER_CREATE);
        }
        UUID newId = UUID.randomUUID();
        jdbc.update(
            "INSERT INTO users (id, tenant_id, name, email, password_hash, pin_code, role) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?::user_role)",
            newId, tenantId, name, email, passwordHash, pinHash, role);

        audit.record(actorUserId, "user_create", "user", newId.toString(),
            Map.of("name", name, "role", role, "email", email != null ? email : ""));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id",   newId.toString());
        result.put("name", name);
        result.put("role", role);
        return result;
    }

    // ── Update ────────────────────────────────────────────────────────────────

    @Transactional
    public void update(UUID actorUserId, String actorRole, UUID targetId,
                       String name, String role) {
        UUID tenantId = TenantContext.require();

        String currentRole = jdbc.query(
            "SELECT role FROM users WHERE id = ? AND tenant_id = ? AND active = true",
            rs -> rs.next() ? rs.getString("role") : null,
            targetId, tenantId);
        if (currentRole == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "User not found");
        }

        // Cannot touch an Owner unless actor is also Owner
        validateTargetRoleAccess(actorRole, currentRole, "modify");
        if (role != null) {
            validateTargetRoleAccess(actorRole, role, "assign role");
        }

        if (name != null && !name.isBlank()) {
            jdbc.update("UPDATE users SET name = ? WHERE id = ? AND tenant_id = ?",
                name, targetId, tenantId);
        }
        if (role != null && !role.isBlank()) {
            if (!Set.of("owner", "manager", "worker").contains(role)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "role must be owner, manager, or worker");
            }
            jdbc.update("UPDATE users SET role = ?::user_role WHERE id = ? AND tenant_id = ?",
                role, targetId, tenantId);
        }

        Map<String, Object> meta = new LinkedHashMap<>();
        if (name != null) meta.put("new_name", name);
        if (role != null) meta.put("new_role", role);
        meta.put("previous_role", currentRole);
        audit.record(actorUserId, "user_update", "user", targetId.toString(), meta);
    }

    // ── Deactivate ────────────────────────────────────────────────────────────

    @Transactional
    public void deactivate(UUID actorUserId, String actorRole, UUID targetId) {
        UUID tenantId = TenantContext.require();

        String currentRole = jdbc.query(
            "SELECT role FROM users WHERE id = ? AND tenant_id = ? AND active = true",
            rs -> rs.next() ? rs.getString("role") : null,
            targetId, tenantId);
        if (currentRole == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                "User not found or already deactivated");
        }

        // Manager cannot deactivate an Owner
        validateTargetRoleAccess(actorRole, currentRole, "deactivate");

        // An owner cannot deactivate themselves (would lock them out)
        if (actorUserId.equals(targetId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Cannot deactivate your own account");
        }

        jdbc.update("UPDATE users SET active = false WHERE id = ? AND tenant_id = ?",
            targetId, tenantId);
        // S7a security fix (approved 2026-12-03): every deactivation ends every live session of the user at once —
        // a deactivated user's refresh token must never mint another access token. Same transaction.
        int revoked = jdbc.update(
            "UPDATE refresh_tokens SET revoked_at = now(), revoked_reason = 'user_deactivated' " +
            "WHERE user_id = ? AND tenant_id = ? AND revoked_at IS NULL",
            targetId, tenantId);

        audit.record(actorUserId, "user_deactivate", "user", targetId.toString(),
            Map.of("deactivated_role", currentRole, "sessions_revoked", revoked));
    }

    // ── Plan keep (Kashier S7b) ────────────────────────────────────────────────

    /**
     * Kashier S7b — the plan keep step deactivates a user the new plan doesn't cover: the SAME deactivation as
     * {@link #deactivate} (active false, every live session revoked 'user_deactivated', one audit row), marked
     * {@code deactivated_reason = 'plan'} so an upgrade may bring it back. Never an owner the caller must keep (PlanKeep
     * always keeps the scheduling / oldest owner). Caller's transaction + tenant context. Returns false when the user
     * was already inactive (nothing done).
     */
    public boolean deactivateForPlan(UUID targetId, UUID keepRunId) {
        UUID tenantId = TenantContext.require();
        int changed = jdbc.update(
            "UPDATE users SET active = false, deactivated_reason = 'plan' WHERE id = ? AND tenant_id = ? AND active = true",
            targetId, tenantId);
        if (changed == 0) return false;
        int revoked = jdbc.update(
            "UPDATE refresh_tokens SET revoked_at = now(), revoked_reason = 'user_deactivated' " +
            "WHERE user_id = ? AND tenant_id = ? AND revoked_at IS NULL",
            targetId, tenantId);
        audit.record(null, "user_deactivate", "user", targetId.toString(),
            Map.of("reason", "plan", "keep_run_id", String.valueOf(keepRunId), "sessions_revoked", revoked));
        return true;
    }

    /**
     * Kashier S7b — an upgrade brings back a user the keep step deactivated ({@code deactivated_reason = 'plan'}
     * ONLY — a user deactivated by hand is never touched). No session is created; they sign in again.
     */
    public boolean reactivateForPlan(UUID targetId, UUID keepRunId) {
        UUID tenantId = TenantContext.require();
        int changed = jdbc.update(
            "UPDATE users SET active = true, deactivated_reason = NULL " +
            "WHERE id = ? AND tenant_id = ? AND active = false AND deactivated_reason = 'plan'",
            targetId, tenantId);
        if (changed == 0) return false;
        audit.record(null, "user_reactivate", "user", targetId.toString(),
            Map.of("reason", "plan", "keep_run_id", String.valueOf(keepRunId)));
        return true;
    }

    // ── Private helpers ───────────────────────────────────────────────────────

    private void validateTargetRoleAccess(String actorRole, String targetRole, String verb) {
        if ("manager".equals(actorRole) && "owner".equals(targetRole)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                "Managers cannot " + verb + " an Owner account");
        }
    }
}
