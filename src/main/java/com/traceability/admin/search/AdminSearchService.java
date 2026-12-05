package com.traceability.admin.search;

import com.traceability.admin.AdminAudit;
import com.traceability.admin.AdminException;
import com.traceability.admin.AdminLoginService.Client;
import com.traceability.admin.AdminPrincipal;
import com.traceability.admin.search.AdminRecordSummaries.Ref;
import com.traceability.admin.search.IdentifierDetector.Interpretation;
import com.traceability.tenancy.TenantContext;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Super admin A2a — global search and reveal.
 *
 * <p>Search: rate limit → {@link IdentifierDetector} (every interpretation) → hatch #18 per interpretation
 * ({@link AdminResolver}, ids + labels only) → merge by record, ≤ 50 → masked summaries read per tenant under
 * {@code TenantContext.runAs} + RLS ({@link AdminRecordSummaries}) → ONE admin_audit_log row {@code search}: the
 * detected types, the match count and the term — as typed, unless an interpretation is a phone or an email, then only
 * {@link SearchTermHasher}'s peppered hash and a masked form.
 *
 * <p>Reveal: one whitelisted field of one record, only with a passkey step-up within 5 minutes; audited
 * ({@code reveal}: tenant, entity, field — never the value).
 */
@Service
public class AdminSearchService {

    private final AdminResolver resolver;
    private final AdminRecordSummaries summaries;
    private final AdminAudit audit;
    private final SearchTermHasher hasher;
    private final AdminSearchRateLimiter limiter;

    public AdminSearchService(AdminResolver resolver, AdminRecordSummaries summaries, AdminAudit audit,
                              SearchTermHasher hasher, AdminSearchRateLimiter limiter) {
        this.resolver = resolver;
        this.summaries = summaries;
        this.audit = audit;
        this.hasher = hasher;
        this.limiter = limiter;
    }

    public Map<String, Object> search(AdminPrincipal p, String q, Client client) {
        if (!hasher.configured()) {
            throw new AdminException(HttpStatus.SERVICE_UNAVAILABLE, "ADMIN_SEARCH_NOT_CONFIGURED",
                    "Search isn't set up on this server yet (ADMIN_AUDIT_PEPPER).");
        }
        String text = q == null ? "" : q.strip();
        if (text.isEmpty()) throw AdminException.badRequest("EMPTY_QUERY", "Type something to search for.");
        if (text.length() > IdentifierDetector.MAX_LENGTH) {
            throw AdminException.badRequest("QUERY_TOO_LONG", "That's too long to be an identifier.");
        }
        if (!limiter.tryAcquire(p.adminUserId())) {
            throw new AdminException(HttpStatus.TOO_MANY_REQUESTS, "SEARCH_RATE_LIMITED",
                    "That's " + limiter.perMinute() + " searches in the last minute. Wait a moment, then search again.");
        }

        List<Interpretation> interps = IdentifierDetector.detect(text);
        Map<String, Match> merged = new LinkedHashMap<>();
        boolean truncated = false;
        for (Interpretation i : interps) {
            List<AdminResolver.Hit> hits = resolver.resolve(i);
            if (hits.size() >= AdminResolver.HATCH_LIMIT) truncated = true;
            for (AdminResolver.Hit h : hits) {
                Match m = merged.computeIfAbsent(h.entityType() + ":" + h.entityId(), k -> new Match(h));
                m.matchedAs.add(i.kind().wire);
            }
        }
        if (merged.size() > AdminResolver.CAP) truncated = true;
        List<Match> shown = new ArrayList<>(merged.values()).subList(0, Math.min(merged.size(), AdminResolver.CAP));

        // Summaries: one runAs per tenant, each a @Transactional read under that tenant's RLS.
        Map<UUID, List<Ref>> byTenant = new LinkedHashMap<>();
        for (Match m : shown) byTenant.computeIfAbsent(m.hit.tenantId(), k -> new ArrayList<>()).add(m.ref());
        Map<String, Map<String, Object>> loaded = new LinkedHashMap<>();
        for (var e : byTenant.entrySet()) {
            loaded.putAll(TenantContext.runAs(e.getKey(), () -> summaries.load(e.getValue())));
        }

        Interpretation personal = interps.stream().filter(i -> i.kind().personal()).findFirst().orElse(null);
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("types", interps.stream().map(i -> i.kind().wire).toList());
        details.put("matches", shown.size());
        details.put("truncated", truncated);
        if (personal != null) {
            details.put("termHash", hasher.hash(personal.kind().wire, personal.value()));
            details.put("termMasked", masked(personal));
        } else {
            details.put("term", text);
        }
        audit.record(p.adminUserId(), "search", client.ip(), client.userAgent(), details);

        Map<String, List<Map<String, Object>>> groups = new LinkedHashMap<>();
        for (Match m : shown) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("tenantId", m.hit.tenantId());
            row.put("tenantName", m.hit.tenantName());
            row.put("entityType", m.hit.entityType());
            row.put("entityId", m.hit.entityId());
            row.put("label", m.hit.label());
            row.put("matchedAs", new ArrayList<>(m.matchedAs));
            Map<String, Object> s = loaded.get(m.ref().key());
            if (s != null) row.put("summary", s);
            groups.computeIfAbsent(m.hit.entityType(), k -> new ArrayList<>()).add(row);
        }
        List<Map<String, Object>> groupList = new ArrayList<>();
        for (var g : groups.entrySet()) groupList.add(Map.of("entityType", g.getKey(), "matches", g.getValue()));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("query", personal != null ? masked(personal) : text);
        out.put("detected", interps.stream().map(i -> Map.of("kind", i.kind().wire, "label", i.kind().label)).toList());
        out.put("total", shown.size());
        out.put("truncated", truncated);
        out.put("cap", AdminResolver.CAP);
        out.put("groups", groupList);
        return out;
    }

    public record RevealBody(UUID tenantId, String entityType, String entityId, String field) {}

    public Map<String, Object> reveal(AdminPrincipal p, RevealBody body, Client client) {
        if (!p.steppedUp(Instant.now())) throw AdminException.stepUpRequired();
        if (body == null || body.tenantId() == null || body.entityId() == null
                || !AdminRecordSummaries.REVEALABLE.getOrDefault(body.entityType(), Set.of()).contains(body.field())) {
            throw AdminException.badRequest("NOT_REVEALABLE", "That field can't be revealed.");
        }
        String value = TenantContext.runAs(body.tenantId(),
                () -> summaries.reveal(body.entityType(), body.entityId(), body.field()));
        if (value == null) throw AdminException.notFound();
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("tenant", body.tenantId().toString());
        details.put("entityType", body.entityType());
        details.put("entityId", body.entityId());
        details.put("field", body.field());
        audit.record(p.adminUserId(), "reveal", client.ip(), client.userAgent(), details);
        return Map.of("value", value);
    }

    static String masked(Interpretation i) {
        return switch (i.kind()) {
            case PHONE -> Masking.phone(i.value());
            case EMAIL -> Masking.email(i.value());
            default -> i.value();
        };
    }

    private static final class Match {
        final AdminResolver.Hit hit;
        final Set<String> matchedAs = new LinkedHashSet<>();

        Match(AdminResolver.Hit hit) {
            this.hit = hit;
        }

        Ref ref() {
            return new Ref(hit.entityType(), hit.entityId());
        }
    }
}
