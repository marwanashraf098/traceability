package com.traceability.billing.entitlements;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Kashier S6b — the "add" checks. Only these refuse, and only an ADD: a receiving finalize (pieces), creating a new
 * user, creating a location; plus the two plan features (Analytics, Bazar POS — new events). Nothing else calls this
 * (PlanLimitGuardTest: packing, returns intake, pickups, transfers, stock take, found-it, Lookup never do), so a tenant
 * over a limit keeps working with everything already in the warehouse, and returns may push it over.
 *
 * <p>A limit check runs inside the caller's transaction: the effective plan ({@link Entitlements}); unlimited → done.
 * Else {@code pg_advisory_xact_lock} on (tenant, dimension) — held to commit, so two finalizes of one tenant count one
 * after the other — then the live count ({@link PlanUsage}). counted + adding > limit → refused (409, the receipt /
 * form stays as it was) when {@link EntitlementSettings#refusing()}; otherwise one log line
 * {@code entitlement WOULD BLOCK tenant=… action=… dimension=… counted=… adding=… limit=…} and nothing is refused.
 * The lock + count run in a NESTED transaction: an error there fails OPEN without spoiling the caller's transaction.
 */
@Component
public class EntitlementGuard {

    private static final Logger log = LoggerFactory.getLogger(EntitlementGuard.class);

    /** One receiving / user / location action name per call site (logged, never shown). */
    public static final String RECEIVING_FINALIZE = "receiving_finalize";
    public static final String FACTORY_RECEIVING_FINALIZE = "factory_receiving_finalize";
    public static final String USER_CREATE = "user_create";
    public static final String BAZAR_SELLER_CREATE = "bazar_seller_create";
    public static final String LOCATION_CREATE = "location_create";
    public static final String BAZAR_LOCATION_CREATE = "bazar_location_create";

    private final Entitlements entitlements;
    private final EntitlementSettings settings;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate nested;

    public EntitlementGuard(Entitlements entitlements, EntitlementSettings settings, JdbcTemplate jdbc,
                            PlatformTransactionManager txm) {
        this.entitlements = entitlements;
        this.settings = settings;
        this.jdbc = jdbc;
        this.nested = new TransactionTemplate(txm);
        this.nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
    }

    public void checkPieces(UUID tenantId, String action, int adding) {
        check(tenantId, action, PlanUsage.PIECES, adding);
    }

    public void checkUsers(UUID tenantId, String action) {
        check(tenantId, action, PlanUsage.USERS, 1);
    }

    public void checkLocations(UUID tenantId, String action) {
        check(tenantId, action, PlanUsage.LOCATIONS, 1);
    }

    private record Over(int limit, long counted) {}

    private void check(UUID tenantId, String action, String dimension, int adding) {
        if (adding <= 0) return;
        Entitlements.Effective e = entitlements.effective(tenantId);
        Integer limit = e.limits().of(dimension);
        if (limit == null) return;
        Over over;
        try {
            over = nested.execute(s -> {
                jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", Object.class,
                    tenantId + ":" + dimension + "-limit");
                long counted = PlanUsage.count(jdbc, tenantId, dimension);
                return counted + adding > limit ? new Over(limit, counted) : null;
            });
        } catch (RuntimeException ex) {
            log.warn("entitlement check unreadable, failing open tenant={} action={} dimension={} error={}", tenantId,
                action, dimension, ex.getClass().getSimpleName());
            return;
        }
        if (over == null) return;
        if (!settings.refusing()) {
            log.info("entitlement WOULD BLOCK tenant={} action={} dimension={} counted={} adding={} limit={}", tenantId,
                action, dimension, over.counted(), adding, over.limit());
            return;
        }
        log.info("entitlement blocked tenant={} action={} dimension={} counted={} adding={} limit={}", tenantId, action,
            dimension, over.counted(), adding, over.limit());
        throw EntitlementException.limit(dimension, over.limit(), over.counted(), adding);
    }

    /**
     * Is {@code feature} usable for this action? True when the plan has it — or when it doesn't but plan features aren't
     * refused ({@link EntitlementSettings#featuresRefusing()} off: one WOULD BLOCK line, {@code dimension=feature:<name>}).
     * Independent of the limit switches (live bug 2026-12-10). Entitlements fails open (unlimited).
     */
    public boolean allows(UUID tenantId, String feature, String action) {
        Entitlements.Effective e = entitlements.effective(tenantId);
        if (e.features().has(feature)) return true;
        if (!settings.featuresRefusing()) {
            log.info("entitlement WOULD BLOCK tenant={} action={} dimension=feature:{} counted=0 adding=1 limit=0",
                tenantId, action, feature);
            return true;
        }
        log.info("entitlement blocked tenant={} action={} dimension=feature:{}", tenantId, action, feature);
        return false;
    }

    /** 403 PLAN_FEATURE_LOCKED unless {@link #allows}. */
    public void requireFeature(UUID tenantId, String feature, String action) {
        if (!allows(tenantId, feature, action)) throw EntitlementException.featureLocked(feature);
    }

    /**
     * Receiving's line warning (addLine never refuses): {limit, counted, adding, remaining} when the receipt's units
     * would pass the piece limit, else null. No lock (the finalize decides).
     */
    public Map<String, Object> pieceWarning(UUID tenantId, int adding) {
        if (adding <= 0) return null;
        Entitlements.Effective e = entitlements.effective(tenantId);
        Integer limit = e.limits().pieces();
        if (limit == null) return null;
        Long counted;
        try {
            counted = nested.execute(s -> PlanUsage.count(jdbc, tenantId, PlanUsage.PIECES));
        } catch (RuntimeException ex) {
            return null;
        }
        if (counted == null || counted + adding <= limit) return null;
        Map<String, Object> w = new LinkedHashMap<>();
        w.put("code", EntitlementException.Code.PIECE_LIMIT_REACHED.name());
        w.put("limit", limit);
        w.put("counted", counted);
        w.put("adding", adding);
        w.put("remaining", Math.max(0, limit - counted));
        w.put("refusing", settings.refusing());
        return w;
    }
}
