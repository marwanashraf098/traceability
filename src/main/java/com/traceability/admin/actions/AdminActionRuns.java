package com.traceability.admin.actions;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceability.admin.AdminDb;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Super admin A4a — the ONE writer of {@code admin_action_runs} on the admin pool (traced_admin). It writes drafts,
 * confirmations, cancellations, expiries, failures and the e-mail bookkeeping; only hatch #20 (the owner) moves a run
 * to 'executing' / 'done' and records its result — V292's guard trigger refuses that from traced_admin.
 *
 * <p>The dry run and its hash are written by SQL from the hatch's own preview in ONE statement
 * ({@code INSERT … SELECT … FROM admin_purge_preview(…)}), so the hash the hatch compares at execute time is never
 * computed or supplied by Java.
 */
@Component
public class AdminActionRuns {

    static final ObjectMapper JSON = new ObjectMapper();
    /** The preview reads ~135 tables and the cross-tenant links; the admin pool's default is 10 s. */
    static final String PREVIEW_TIMEOUT = "SET LOCAL statement_timeout = '120s'";

    private final AdminDb db;

    public AdminActionRuns(AdminDb db) {
        this.db = db;
    }

    public record Run(UUID id, ActionKind kind, UUID tenantId, String tenantLabel, Map<String, Object> params,
                      String status, UUID createdBy, String createdByEmail, Instant createdAt,
                      Map<String, Object> dryRun, String dryRunHash, UUID confirmedBy, String confirmedByEmail,
                      Instant confirmedAt, Instant executedAt, Map<String, Object> result, String error,
                      Instant endedAt, Instant backupDeletedAt, boolean noticePending) {}

    private static final String SELECT = """
            SELECT r.*, r.params::text AS params_t, r.dry_run::text AS dry_run_t, r.result::text AS result_t,
                   cu.email AS created_by_email, fu.email AS confirmed_by_email
              FROM admin_action_runs r
              JOIN admin_users cu ON cu.id = r.created_by
              LEFT JOIN admin_users fu ON fu.id = r.confirmed_by
            """;

    /** The hatch's preview of one tenant (aggregates only). Empty when the tenant doesn't exist. */
    public Optional<Map<String, Object>> preview(ActionKind kind, UUID tenantId) {
        String json = db.inTx(() -> {
            db.jdbc().execute(PREVIEW_TIMEOUT);
            return db.jdbc().queryForObject("SELECT admin_purge_preview(?, ?)::text", String.class, tenantId, kind.wire);
        });
        Map<String, Object> m = map(json);
        return Boolean.TRUE.equals(m.get("found")) ? Optional.of(m) : Optional.empty();
    }

    /**
     * A draft with a fresh dry run — written only when the tenant exists and every release check passes (checked in
     * the same statement). Empty = not written. Throws DuplicateKeyException when the tenant already has a live run.
     */
    public Optional<UUID> insertDraft(ActionKind kind, UUID tenantId, Map<String, Object> params, UUID createdBy) {
        String p = json(params);
        List<UUID> ids = db.inTx(() -> {
            db.jdbc().execute(PREVIEW_TIMEOUT);
            return db.jdbc().queryForList("""
                    INSERT INTO admin_action_runs (kind, tenant_id, tenant_label, params, created_by, dry_run, dry_run_hash)
                    SELECT ?, ?, left(p -> 'tenant' ->> 'name', 200), ?::jsonb, ?, p,
                           encode(sha256(convert_to(p::text, 'UTF8')), 'hex')
                      FROM admin_purge_preview(?, ?) p
                     WHERE (p ->> 'found')::boolean
                       AND NOT EXISTS (SELECT 1 FROM jsonb_array_elements(p -> 'checks') c WHERE NOT (c ->> 'ok')::boolean)
                    RETURNING id""", UUID.class, kind.wire, tenantId, p, createdBy, tenantId, kind.wire);
        });
        return ids.isEmpty() ? Optional.empty() : Optional.of(ids.get(0));
    }

    // ── A5b — billing kinds (executed in Java; V294's guard allows exactly these transitions) ───────────────────────

    /**
     * A billing draft with its dry run (computed by billing under RLS) frozen; the hash is computed by SQL from the
     * stored jsonb, the same way {@link #hashOf} recomputes it before execute. Throws DuplicateKeyException when the
     * tenant already has a live run.
     */
    public UUID insertBillingDraft(ActionKind kind, UUID tenantId, String tenantLabel, Map<String, Object> params,
                                   UUID createdBy, Map<String, Object> dryRun) {
        if (!kind.billing) throw new IllegalArgumentException("not a billing kind");
        return db.jdbc().queryForObject("""
                INSERT INTO admin_action_runs (kind, tenant_id, tenant_label, params, created_by, dry_run, dry_run_hash)
                SELECT ?, ?, left(?, 200), ?::jsonb, ?, d, encode(sha256(convert_to(d::text, 'UTF8')), 'hex')
                  FROM (SELECT ?::jsonb AS d) x
                RETURNING id""", UUID.class, kind.wire, tenantId, tenantLabel == null ? "" : tenantLabel, json(params),
                createdBy, json(dryRun));
    }

    /** The hash a dry run would get ({@link #insertBillingDraft}'s formula). */
    public String hashOf(Map<String, Object> dryRun) {
        return db.jdbc().queryForObject("SELECT encode(sha256(convert_to(?::jsonb::text, 'UTF8')), 'hex')",
                String.class, json(dryRun));
    }

    /** confirmed → executing (the one-executor guard). False when the run isn't confirmed any more. */
    public boolean markExecuting(UUID id) {
        return db.jdbc().update("UPDATE admin_action_runs SET status = 'executing' WHERE id = ? AND status = 'confirmed' "
                + "AND kind = ANY (?)", id, billingWires()) == 1;
    }

    /** executing → done with the result (before / after / outcome). */
    public boolean markDone(UUID id, Map<String, Object> result) {
        return db.jdbc().update("""
                UPDATE admin_action_runs SET status = 'done', executed_at = now(), ended_at = now(), result = ?::jsonb,
                       notice_pending = true, notice_since = now(), notice_sent_to = '{}'
                 WHERE id = ? AND status = 'executing'""", json(result), id) == 1;
    }

    /** executing → failed with a code (and what billing said), nothing applied. */
    public boolean failExecuting(UUID id, String error, Map<String, Object> result) {
        return db.jdbc().update("""
                UPDATE admin_action_runs SET status = 'failed', error = left(?, 200), ended_at = now(),
                       result = ?::jsonb, notice_pending = true, notice_since = now(), notice_sent_to = '{}'
                 WHERE id = ? AND status = 'executing'""", error, result == null ? null : json(result), id) == 1;
    }

    /** Billing runs still 'executing' 15 minutes after their confirmation (a crash between apply and record). */
    public List<Run> stuckBillingRuns() {
        return db.jdbc().query(SELECT + " WHERE r.status = 'executing' AND r.kind = ANY (?) "
                + "AND r.confirmed_at < now() - interval '15 minutes' ORDER BY r.created_at", this::row,
                (Object) billingWires());
    }

    private static String[] billingWires() {
        return java.util.Arrays.stream(ActionKind.values()).filter(k -> k.billing).map(k -> k.wire)
                .toArray(String[]::new);
    }

    public Optional<Run> find(UUID id) {
        List<Run> r = db.jdbc().query(SELECT + " WHERE r.id = ?", this::row, id);
        return r.isEmpty() ? Optional.empty() : Optional.of(r.get(0));
    }

    public List<Run> list(ActionKind kind, String status, UUID tenantId, int limit) {
        StringBuilder sql = new StringBuilder(SELECT).append(" WHERE true");
        List<Object> args = new ArrayList<>();
        if (kind != null) { sql.append(" AND r.kind = ?"); args.add(kind.wire); }
        if (status != null) { sql.append(" AND r.status = ?"); args.add(status); }
        if (tenantId != null) { sql.append(" AND r.tenant_id = ?"); args.add(tenantId); }
        sql.append(" ORDER BY r.created_at DESC, r.id DESC LIMIT ?");
        args.add(limit);
        return db.jdbc().query(sql.toString(), this::row, args.toArray());
    }

    /** draft → confirmed, with the session and passkey of the step-up. False when the run isn't a draft any more. */
    public boolean confirm(UUID id, UUID adminUserId, UUID sessionId, byte[] credentialId) {
        return db.jdbc().update("""
                UPDATE admin_action_runs SET status = 'confirmed', confirmed_by = ?, confirmed_at = now(),
                       confirm_session_id = ?, confirm_credential_id = ?
                 WHERE id = ? AND status = 'draft'""", adminUserId, sessionId, credentialId, id) == 1;
    }

    /** Hatch #20, in one transaction. Returns the result JSON. Any refusal / failure rolls everything back. */
    public Map<String, Object> execute(UUID id, UUID tenantId, ActionKind kind) {
        String json = db.inTx(() -> {
            // The effective timeout for the hatch call (one statement). Sized from the 2026-12-08 rehearsal.
            db.jdbc().execute("SET LOCAL statement_timeout = '600s'");
            return db.jdbc().queryForObject("SELECT admin_purge_execute(?, ?, ?)::text", String.class, id, tenantId,
                    kind.wire);
        });
        return map(json);
    }

    /** A run that didn't execute ends as failed (with a code, never a database message). */
    public boolean fail(UUID id, String error) {
        return db.jdbc().update("""
                UPDATE admin_action_runs SET status = 'failed', error = left(?, 200), ended_at = now(),
                       notice_pending = true, notice_since = now(), notice_sent_to = '{}'
                 WHERE id = ? AND status IN ('draft', 'confirmed')""", error, id) == 1;
    }

    public boolean cancel(UUID id) {
        return db.jdbc().update("UPDATE admin_action_runs SET status = 'cancelled', ended_at = now() "
                + "WHERE id = ? AND status IN ('draft', 'confirmed')", id) == 1;
    }

    public boolean expire(UUID id) {
        return db.jdbc().update("UPDATE admin_action_runs SET status = 'expired', ended_at = now() "
                + "WHERE id = ? AND status IN ('draft', 'confirmed')", id) == 1;
    }

    /** Confirmed runs not executed within 10 minutes, and drafts older than an hour. */
    public List<UUID> stale() {
        return db.jdbc().queryForList("""
                SELECT id FROM admin_action_runs
                 WHERE (status = 'confirmed' AND confirmed_at < now() - interval '10 minutes')
                    OR (status = 'draft' AND created_at < now() - interval '1 hour')
                 ORDER BY created_at""", UUID.class);
    }

    // ── mapping ─────────────────────────────────────────────────────────────────────────────────────────────────

    private Run row(ResultSet rs, int i) throws SQLException {
        return new Run((UUID) rs.getObject("id"), ActionKind.fromWire(rs.getString("kind")).orElseThrow(),
                (UUID) rs.getObject("tenant_id"), rs.getString("tenant_label"), map(rs.getString("params_t")),
                rs.getString("status"), (UUID) rs.getObject("created_by"), rs.getString("created_by_email"),
                inst(rs.getTimestamp("created_at")), map(rs.getString("dry_run_t")), rs.getString("dry_run_hash"),
                (UUID) rs.getObject("confirmed_by"), rs.getString("confirmed_by_email"),
                inst(rs.getTimestamp("confirmed_at")), inst(rs.getTimestamp("executed_at")),
                rs.getString("result_t") == null ? null : map(rs.getString("result_t")), rs.getString("error"),
                inst(rs.getTimestamp("ended_at")), inst(rs.getTimestamp("backup_deleted_at")),
                rs.getBoolean("notice_pending"));
    }

    static Instant inst(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    static Map<String, Object> map(String json) {
        if (json == null) return new LinkedHashMap<>();
        try {
            return JSON.readValue(json, new TypeReference<LinkedHashMap<String, Object>>() {});
        } catch (Exception e) {
            throw new IllegalStateException("unreadable action JSON", e);
        }
    }

    static String json(Object o) {
        try {
            return JSON.writeValueAsString(o);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
