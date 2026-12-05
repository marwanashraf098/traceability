package com.traceability.admin.search;

import com.traceability.admin.AdminDb;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

/**
 * Super admin A2a — the ONE caller of hatch #18's {@code admin_resolve} (V269), on the admin pool as traced_admin
 * (the only role with EXECUTE). It gets ids and non-PII labels, nothing else.
 */
@Component
public class AdminResolver {

    /** The hatch returns at most this many rows per interpretation (the panel shows {@link #CAP}). */
    public static final int HATCH_LIMIT = 51;
    public static final int CAP = 50;

    private final AdminDb db;

    public AdminResolver(AdminDb db) {
        this.db = db;
    }

    public record Hit(UUID tenantId, String tenantName, String entityType, String entityId, String label) {}

    public List<Hit> resolve(IdentifierDetector.Interpretation i) {
        return db.jdbc().query("SELECT tenant_id, tenant_name, entity_type, entity_id, match_label FROM admin_resolve(?, ?)",
                (rs, n) -> new Hit(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getString(5)),
                i.kind().wire, i.value());
    }
}
