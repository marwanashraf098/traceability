package com.traceability.billing.entitlements;

import com.traceability.inventory.PieceStatus;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Kashier S6b — what a tenant uses against its plan's limits. Live queries (never a cached counter), on the caller's
 * transaction and tenant context:
 * <ul>
 *   <li>{@link #PIECES}: pieces in {@link PieceStatus#COUNTS_TOWARD_LIMIT}. The statuses are written into the SQL as
 *       literals, never a bound parameter (a generic plan cached under one tenant must not carry another's estimate);
 *       an index-only scan on {@code pieces_tenant_status}.</li>
 *   <li>{@link #USERS}: active users (owners, managers, workers — one row per person). A station / tablet is not a
 *       user row, so it never counts.</li>
 *   <li>{@link #LOCATIONS}: locations not archived (bazar event and vendor locations included).</li>
 * </ul>
 */
public final class PlanUsage {

    public static final String PIECES = "pieces";
    public static final String USERS = "users";
    public static final String LOCATIONS = "locations";
    public static final java.util.List<String> DIMENSIONS = java.util.List.of(PIECES, USERS, LOCATIONS);

    /** The counted statuses as an SQL literal list, e.g. {@code 'available','reserved'}. */
    public static final String COUNTED_STATUSES_SQL = PieceStatus.COUNTS_TOWARD_LIMIT.stream()
        .map(s -> "'" + s.db + "'").sorted().collect(Collectors.joining(","));

    /** {@code p} is the pieces alias. */
    public static String countedPieceSql(String p) {
        return p + ".status IN (" + COUNTED_STATUSES_SQL + ")";
    }

    static final String PIECES_SQL =
        "SELECT count(*) FROM pieces p WHERE p.tenant_id = ? AND " + countedPieceSql("p");
    static final String USERS_SQL = "SELECT count(*) FROM users WHERE tenant_id = ? AND active";
    static final String LOCATIONS_SQL = "SELECT count(*) FROM locations WHERE tenant_id = ? AND archived_at IS NULL";

    private PlanUsage() {}

    public static long count(JdbcTemplate jdbc, UUID tenantId, String dimension) {
        String sql = switch (dimension) {
            case PIECES -> PIECES_SQL;
            case USERS -> USERS_SQL;
            case LOCATIONS -> LOCATIONS_SQL;
            default -> throw new IllegalArgumentException("unknown dimension");
        };
        Long n = jdbc.queryForObject(sql, Long.class, tenantId);
        return n == null ? 0 : n;
    }
}
