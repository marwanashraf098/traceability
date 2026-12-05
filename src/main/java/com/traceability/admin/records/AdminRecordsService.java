package com.traceability.admin.records;

import com.traceability.admin.AdminAudit;
import com.traceability.admin.AdminException;
import com.traceability.admin.AdminLoginService.Client;
import com.traceability.admin.AdminPrincipal;
import com.traceability.tenancy.TenantContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Super admin A2b — opens one record: reads its view under the record's own tenant ({@code TenantContext.runAs} + a
 * read-only transaction on app_user + RLS — {@link AdminRecordReads}) and writes ONE admin_audit_log row {@code view}
 * (tenant, entity type, entity id, found) — never anything the view showed. The ids come from hatch #18's results or
 * from links inside these views; an id of another tenant is not found (404).
 *
 * <p>Types: order, piece, shipment / unlinked_delivery (the AWB view), merchant (id = the tenant id). A search hit of
 * another type opens the view it belongs to: return_request and exchange → their order, user → the merchant.
 */
@Service
public class AdminRecordsService {

    public static final List<String> TYPES = List.of(
            "order", "piece", "shipment", "unlinked_delivery", "merchant", "return_request", "exchange", "user");

    private final AdminRecordReads reads;
    private final AdminAudit audit;
    private final Resolver resolver;

    public AdminRecordsService(AdminRecordReads reads, AdminAudit audit, Resolver resolver) {
        this.reads = reads;
        this.audit = audit;
        this.resolver = resolver;
    }

    public Map<String, Object> open(AdminPrincipal p, String type, UUID tenantId, String id, Client client) {
        if (!TYPES.contains(type) || tenantId == null || id == null || id.isBlank() || id.length() > 100) {
            throw AdminException.notFound();
        }
        Target target = null;
        Map<String, Object> view = null;
        String tenantName = null;
        boolean failed = true;
        try {
            target = TenantContext.runAs(tenantId, () -> resolver.resolve(type, tenantId, id));
            Target t = target;
            view = t == null ? null : TenantContext.runAs(tenantId, () -> load(t));
            tenantName = view == null ? null : TenantContext.runAs(tenantId, resolver::tenantName);
            failed = false;
        } finally {
            // Every open is audited — found, not found, or failed.
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("tenant", tenantId.toString());
            details.put("entityType", type);
            details.put("entityId", id);
            if (target != null && !target.type().equals(type)) {
                details.put("openedAs", target.type());
                details.put("openedId", target.id());
            }
            details.put("found", view != null);
            if (failed) details.put("failed", true);
            audit.record(p.adminUserId(), "view", client.ip(), client.userAgent(), details);
        }
        if (view == null) throw AdminException.notFound();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", target.type());
        out.put("id", target.id());
        out.put("tenantId", tenantId.toString());
        out.put("tenantName", tenantName);
        out.put("view", view);
        return out;
    }

    private Map<String, Object> load(Target t) {
        Supplier<Map<String, Object>> s = switch (t.type()) {
            case "order" -> () -> reads.order(UUID.fromString(t.id()));
            case "piece" -> () -> reads.piece(t.id());
            case "shipment" -> () -> reads.awbByShipment(UUID.fromString(t.id()));
            case "unlinked_delivery" -> () -> reads.awbByUnlinked(Long.parseLong(t.id()));
            case "merchant" -> reads::merchant;
            default -> () -> null;
        };
        return s.get();
    }

    record Target(String type, String id) {}

    /** Turns the requested type + id into the view to open — read-only, under the tenant (RLS). */
    @Service
    public static class Resolver {

        private final JdbcTemplate jdbc;

        public Resolver(JdbcTemplate jdbc) {
            this.jdbc = jdbc;
        }

        @Transactional(readOnly = true)
        public Target resolve(String type, UUID tenantId, String id) {
            UUID uuid = uuid(id);
            return switch (type) {
                case "order", "shipment" -> uuid == null ? null : new Target(type, uuid.toString());
                case "piece" -> new Target(type, id);
                case "unlinked_delivery" -> id.matches("^[0-9]{1,18}$") ? new Target(type, id) : null;
                case "merchant", "user" -> {
                    if ("merchant".equals(type)) yield tenantId.toString().equals(id) ? new Target("merchant", id) : null;
                    List<UUID> u = uuid == null ? List.of() : jdbc.queryForList(
                            "SELECT tenant_id FROM users WHERE id = ? AND tenant_id = ?", UUID.class, uuid, tenantId);
                    yield u.isEmpty() ? null : new Target("merchant", tenantId.toString());
                }
                case "return_request" -> {
                    List<UUID> o = uuid == null ? List.of() : jdbc.queryForList(
                            "SELECT order_id FROM return_requests WHERE id = ? AND tenant_id = ?", UUID.class, uuid, tenantId);
                    yield o.isEmpty() || o.get(0) == null ? null : new Target("order", o.get(0).toString());
                }
                case "exchange" -> {
                    List<Map<String, Object>> e = uuid == null ? List.of() : jdbc.queryForList(
                            "SELECT matched_order_id, outbound_order_id FROM exchanges WHERE id = ? AND tenant_id = ?",
                            uuid, tenantId);
                    if (e.isEmpty()) yield null;
                    Object o = e.get(0).get("matched_order_id") != null ? e.get(0).get("matched_order_id")
                            : e.get(0).get("outbound_order_id");
                    yield o == null ? null : new Target("order", o.toString());
                }
                default -> null;
            };
        }

        @Transactional(readOnly = true)
        public String tenantName() {
            List<String> n = jdbc.queryForList("SELECT name FROM tenants WHERE id = ?", String.class,
                    TenantContext.require());
            return n.isEmpty() ? null : n.get(0);
        }

        private static UUID uuid(String s) {
            try {
                return UUID.fromString(s);
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
    }
}
