package com.traceability.admin.actions;

import java.util.Arrays;
import java.util.Optional;

/**
 * Super admin A4a — the ONLY admin actions that exist. Code-registered: there is no free-form or generic "run this"
 * action, and every kind is executed by hatch #20 ({@code admin_purge_execute}), which re-checks everything itself.
 * Both kinds change a merchant's data, so both need a passkey step-up within 5 minutes AND the merchant's name typed.
 */
public enum ActionKind {

    /** Revoke every session and phone pairing, turn every user off, stop Bosta polling (the purge's first step). */
    SIGN_OUT("sign_out", "Sign everyone out"),
    /** Back up, then delete every row of one merchant (after sign-out + 30 minutes, every release check passing). */
    PURGE("purge", "Delete merchant");

    public final String wire;
    public final String label;

    ActionKind(String wire, String label) {
        this.wire = wire;
        this.label = label;
    }

    public static Optional<ActionKind> fromWire(String w) {
        return Arrays.stream(values()).filter(k -> k.wire.equals(w)).findFirst();
    }
}
