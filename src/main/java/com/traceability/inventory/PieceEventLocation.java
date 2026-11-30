package com.traceability.inventory;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.UUID;

/**
 * Which location a piece event records when the caller has none (ClickUp 123ru7v2cc0, commit 2, approved 2026-11-30):
 * the piece's own current_location_id, else the tenant's main warehouse (is_fulfillment) — the same fallback as
 * ReturnService.restock. No main warehouse → null (the event is written exactly as before; never a refusal, so a
 * return scan or a courier update is never blocked by it). Old NULL rows are never backfilled.
 *
 * Not a bean: built on the caller's JdbcTemplate, read on the caller's connection and tenant context (run it inside a
 * transaction — RLS sees nothing otherwise).
 */
public final class PieceEventLocation {

    private PieceEventLocation() {}

    /** {@code requested} when given, else the tenant's main warehouse, else null. */
    public static UUID orMain(JdbcTemplate jdbc, UUID tenantId, UUID requested) {
        if (requested != null) return requested;
        List<UUID> main = jdbc.queryForList(
            "SELECT id FROM locations WHERE tenant_id = ? AND is_fulfillment = true", UUID.class, tenantId);
        return main.isEmpty() ? null : main.get(0);
    }

    /** The piece's current_location_id, else the tenant's main warehouse, else null. */
    public static UUID currentOrMain(JdbcTemplate jdbc, UUID tenantId, String pieceId) {
        List<UUID> current = jdbc.queryForList(
            "SELECT current_location_id FROM pieces WHERE id = ? AND tenant_id = ?", UUID.class, pieceId, tenantId);
        return orMain(jdbc, tenantId, current.isEmpty() ? null : current.get(0));
    }
}
