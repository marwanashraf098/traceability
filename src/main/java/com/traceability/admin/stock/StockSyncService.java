package com.traceability.admin.stock;

import com.traceability.admin.AdminAudit;
import com.traceability.admin.AdminException;
import com.traceability.admin.AdminLoginService.Client;
import com.traceability.admin.AdminPrincipal;
import com.traceability.admin.platform.AdminTenantLoop;
import com.traceability.admin.platform.AdminTenantLoop.Tenant;
import com.traceability.admin.snapshot.TenantSnapshots;
import com.traceability.admin.stock.StockSyncFacts.Summary;
import com.traceability.tenancy.TenantContext;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Super admin A3c — the Stock sync page: one row per merchant and a per-merchant drill-down. Read-only; no retry here
 * (A4). One {@code stock_sync_view} audit row per load (counts / tenant id only). Since A3p the list reads the
 * background snapshot ({@link TenantSnapshots}, one SELECT): a merchant with no row yet is {@code computing}, one whose
 * read failed {@code unavailable}, one the snapshot doesn't check (flagged Test account / Ignore in health —
 * {@code SnapshotTiers}) {@code notChecked}. The drill-down stays a live read of that one merchant.
 */
@Service
public class StockSyncService {

    /** A queued / pending push older than this counts as "stuck waiting" (amber) — or as held while a hold applies. */
    public static final Duration WAITING_TOO_LONG = Duration.ofHours(1);

    private final AdminTenantLoop loop;
    private final StockSyncFacts facts;
    private final AdminAudit audit;
    private final TenantSnapshots snapshots;

    public StockSyncService(AdminTenantLoop loop, StockSyncFacts facts, AdminAudit audit, TenantSnapshots snapshots) {
        this.loop = loop;
        this.facts = facts;
        this.audit = audit;
        this.snapshots = snapshots;
    }

    /** off (sync not on / no store) · red (ambiguous, gave up, held, main warehouse unlinked) · amber · green. */
    static String level(Summary s, Instant now) {
        if (!s.storeConnected() || !s.syncEnabled()) return "off";
        if (s.ambiguous() > 0 || s.adjustments().get("gaveUp").count() > 0 || s.hold() != null || !s.mainLinked()) {
            return "red";
        }
        boolean oldWaiting = oldest(s, "waiting") != null && oldest(s, "waiting").isBefore(now.minus(WAITING_TOO_LONG));
        if (s.failing() > 0 || oldWaiting || s.locationProblems() > 0
                || (s.drift() != null && s.drift().confirmed() > 0)) return "amber";
        return "green";
    }

    static Instant oldest(Summary s, String bucket) {
        Instant o = s.adjustments().get(bucket) == null ? null : s.adjustments().get(bucket).oldestAt();
        for (Map<String, StockSyncFacts.Bucket> b : s.batches().values()) {
            StockSyncFacts.Bucket x = b.get(bucket);
            if (x != null && x.oldestAt() != null && (o == null || x.oldestAt().isBefore(o))) o = x.oldestAt();
        }
        return o;
    }

    private static final org.slf4j.Logger TIMING = org.slf4j.LoggerFactory.getLogger("com.traceability.admin.timing");

    public Map<String, Object> list(AdminPrincipal p, Client client) {
        long t0 = System.nanoTime();
        try {
            return listTimed(p, client);
        } finally {
            TIMING.info("admin endpoint timing view=stock ms={}", com.traceability.admin.platform.AdminTimings.ms(t0));
        }
    }

    private Map<String, Object> listTimed(AdminPrincipal p, Client client) {
        Map<UUID, TenantSnapshots.Row> snap = com.traceability.admin.platform.AdminTimings.time("stock.snapshot",
                snapshots::all);
        Instant now = Instant.now();
        Instant newest = null;
        List<Map<String, Object>> rows = new ArrayList<>();
        int unavailable = 0;
        for (Tenant t : loop.tenants()) {
            TenantSnapshots.Row r = snap.get(t.id());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("tenantId", t.id().toString());
            m.put("name", t.name());
            if (r == null || r.computedAt() == null) {
                m.put("level", "grey");
                m.put("computing", true);
                rows.add(m);
                continue;
            }
            if (newest == null || r.computedAt().isAfter(newest)) newest = r.computedAt();
            m.put("computedAt", r.computedAt().toString());
            if (r.stock() == null && r.partial() && !r.failed("stock")) {
                m.put("level", "grey");
                m.put("notChecked", true);
            } else if (r.stock() == null) {
                unavailable++;
                m.put("level", "grey");
                m.put("unavailable", true);
            } else {
                Summary x = r.stock();
                m.put("level", level(x, now));
                m.put("syncEnabled", x.syncEnabled());
                m.put("storeStatus", x.storeStatus());
                m.put("hold", x.hold());
                m.put("setup", x.setup());
                m.put("failing", x.failing());
                m.put("ambiguous", x.ambiguous());
                m.put("gaveUp", x.adjustments().get("gaveUp").count());
                m.put("waiting", x.waiting());
                Instant of = oldest(x, "failed"), oa = oldest(x, "ambiguous");
                Instant oldestFailing = of == null ? oa : oa == null ? of : of.isBefore(oa) ? of : oa;
                m.put("oldestFailingAt", oldestFailing == null ? null : oldestFailing.toString());
                m.put("lastError", x.lastError());
                m.put("mainLinked", x.mainLinked());
                m.put("locationProblems", x.locationProblems());
                m.put("drift", x.drift());
            }
            rows.add(m);
        }
        rows.sort((a, b) -> Integer.compare(rank((String) b.get("level")), rank((String) a.get("level"))));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("asOf", (newest == null ? now : newest).toString());
        out.put("merchants", rows);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("view", "list");
        d.put("tenants", rows.size());
        d.put("unavailable", unavailable);
        audit.record(p.adminUserId(), "stock_sync_view", client.ip(), client.userAgent(), d);
        return out;
    }

    public Map<String, Object> merchant(AdminPrincipal p, Client client, UUID tenantId) {
        Tenant t = loop.tenants().stream().filter(x -> x.id().equals(tenantId)).findFirst()
                .orElseThrow(AdminException::notFound);
        Map<String, Object> d = TenantContext.runAs(tenantId, () -> facts.detail(tenantId));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tenantId", tenantId.toString());
        out.put("name", t.name());
        out.put("level", level((Summary) d.get("summary"), Instant.now()));
        out.putAll(d);
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("view", "merchant");
        a.put("tenant", tenantId.toString());
        audit.record(p.adminUserId(), "stock_sync_view", client.ip(), client.userAgent(), a);
        return out;
    }

    private static int rank(String level) {
        return switch (level) { case "red" -> 4; case "amber" -> 3; case "grey" -> 2; case "green" -> 1; default -> 0; };
    }
}
