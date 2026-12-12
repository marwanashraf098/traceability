package com.traceability.admin.actions;

import java.util.Arrays;
import java.util.Optional;

/**
 * Super admin A4a / A5b — the ONLY admin actions that exist. Code-registered: there is no free-form or generic "run
 * this" action.
 *
 * <p>A4a kinds ({@code sign_out}, {@code purge}) are executed by hatch #20 ({@code admin_purge_execute}), which
 * re-checks everything itself. A5b BILLING kinds are executed in Java through billing's own services
 * ({@code billing.onbehalf.BillingOnBehalf}, app_user, RLS) — V294's guard lets traced_admin execute only those, and
 * hatch #20 refuses them. Every kind needs a passkey step-up within 5 minutes; {@link #typedName} kinds also need the
 * merchant's name typed.
 */
public enum ActionKind {

    /** Revoke every session and phone pairing, turn every user off, stop Bosta polling (the purge's first step). */
    SIGN_OUT("sign_out", "Sign everyone out", false, true),
    /** Back up, then delete every row of one merchant (after sign-out + 30 minutes, every release check passing). */
    PURGE("purge", "Delete merchant", false, true),

    // ── A5b — subscription actions (billing) ──
    TRIAL_EXTEND("trial_extend", "Extend trial", true, false),
    TRIAL_EXTEND_UNDO("trial_extend_undo", "Undo last trial extension", true, false),
    COMPLIMENTARY_MONTH("complimentary_month", "Next month free", true, true),
    PLAN_DOWNGRADE("plan_downgrade", "Downgrade at period end", true, false),
    CANCEL_AT_PERIOD_END("cancel_at_period_end", "Cancel at period end", true, true),
    CANCEL_UNDO("cancel_undo", "Undo cancel", true, false),
    RECEIPT_COPY("receipt_copy", "Send a receipt copy", true, false),
    RETRY_CHARGE("retry_charge", "Retry the failed charge", true, false);

    public final String wire;
    public final String label;
    /** Executed in Java through billing's services (A5b), never by hatch #20. */
    public final boolean billing;
    /** The merchant's name must be typed to confirm. */
    public final boolean typedName;

    ActionKind(String wire, String label, boolean billing, boolean typedName) {
        this.wire = wire;
        this.label = label;
        this.billing = billing;
        this.typedName = typedName;
    }

    public static Optional<ActionKind> fromWire(String w) {
        return Arrays.stream(values()).filter(k -> k.wire.equals(w)).findFirst();
    }
}
