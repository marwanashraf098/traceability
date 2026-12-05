package com.traceability.admin.merchants;

import com.traceability.admin.AdminAudit;
import com.traceability.admin.AdminDb;
import com.traceability.admin.AdminException;
import com.traceability.admin.AdminLoginService.Client;
import com.traceability.admin.AdminPrincipal;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Super admin A3a — the ONE reader / writer of {@code admin_tenant_flags} (V282), on the admin pool as traced_admin.
 * A tenant without a row has every flag off. Each change writes ONE admin_audit_log row {@code tenant_flags_changed}
 * with the flags before / after — the note's text is never copied into the audit log, only whether it changed.
 */
@Component
public class AdminTenantFlags {

    public static final int NOTE_MAX = 500;

    private final AdminDb db;
    private final AdminAudit audit;

    public AdminTenantFlags(AdminDb db, AdminAudit audit) {
        this.db = db;
        this.audit = audit;
    }

    public record Flags(boolean isTest, boolean ignoreInHealth, String note, Instant updatedAt) {
        public static final Flags NONE = new Flags(false, false, null, null);
    }

    public record Change(Boolean isTest, Boolean ignoreInHealth, String note) {}

    public Map<UUID, Flags> all() {
        Map<UUID, Flags> out = new HashMap<>();
        db.jdbc().query("SELECT tenant_id, is_test, ignore_in_health, note, updated_at FROM admin_tenant_flags", rs -> {
            Timestamp at = rs.getTimestamp("updated_at");
            out.put(rs.getObject("tenant_id", UUID.class), new Flags(rs.getBoolean("is_test"),
                    rs.getBoolean("ignore_in_health"), rs.getString("note"), at == null ? null : at.toInstant()));
        });
        return out;
    }

    public Flags get(UUID tenantId) {
        List<Flags> f = db.jdbc().query(
                "SELECT is_test, ignore_in_health, note, updated_at FROM admin_tenant_flags WHERE tenant_id = ?",
                (rs, i) -> new Flags(rs.getBoolean("is_test"), rs.getBoolean("ignore_in_health"), rs.getString("note"),
                        rs.getTimestamp("updated_at").toInstant()), tenantId);
        return f.isEmpty() ? Flags.NONE : f.get(0);
    }

    /** Applies the fields present in {@code c} (null = unchanged). Unknown tenant → 404. */
    public Flags update(AdminPrincipal p, UUID tenantId, Change c, Client client) {
        String note = c.note() == null ? null : c.note().strip();
        if (note != null && note.codePointCount(0, note.length()) > NOTE_MAX) {
            throw AdminException.badRequest("NOTE_TOO_LONG",
                    "The note can be at most " + NOTE_MAX + " characters.");
        }
        Flags[] result = new Flags[2];
        try {
            db.inTx(() -> {
                Flags before = get(tenantId);
                boolean isTest = c.isTest() == null ? before.isTest() : c.isTest();
                boolean ignore = c.ignoreInHealth() == null ? before.ignoreInHealth() : c.ignoreInHealth();
                String newNote = c.note() == null ? before.note() : (note.isEmpty() ? null : note);
                db.jdbc().update("""
                        INSERT INTO admin_tenant_flags (tenant_id, is_test, ignore_in_health, note, updated_by, updated_at)
                        VALUES (?, ?, ?, ?, ?, now())
                        ON CONFLICT (tenant_id) DO UPDATE SET is_test = EXCLUDED.is_test,
                            ignore_in_health = EXCLUDED.ignore_in_health, note = EXCLUDED.note,
                            updated_by = EXCLUDED.updated_by, updated_at = now()""",
                        tenantId, isTest, ignore, newNote, p.adminUserId());
                result[0] = before;
                result[1] = get(tenantId);
                return null;
            });
        } catch (DataIntegrityViolationException e) {
            throw AdminException.notFound(); // no such tenant (FK)
        }
        Flags before = result[0], after = result[1];
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("tenant", tenantId.toString());
        d.put("before", Map.of("isTest", before.isTest(), "ignoreInHealth", before.ignoreInHealth()));
        d.put("after", Map.of("isTest", after.isTest(), "ignoreInHealth", after.ignoreInHealth()));
        if (!Objects.equals(before.note(), after.note())) d.put("note", "note changed");
        audit.record(p.adminUserId(), "tenant_flags_changed", client.ip(), client.userAgent(), d);
        return after;
    }
}
