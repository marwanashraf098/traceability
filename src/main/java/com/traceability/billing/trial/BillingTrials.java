package com.traceability.billing.trial;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.traceability.billing.BillingLaunch;
import com.traceability.billing.BillingRollout;
import com.traceability.billing.BillingSubscriptionWriter;
import com.traceability.billing.PaidPlansAnnouncement;
import com.traceability.tenancy.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Kashier S8 — the free trial (2 weeks of Max, no card; S8 Step 0 decisions 1–12, approved 2026-12-05).
 *
 * <ul>
 *   <li><b>Start</b> ({@link #onTenantCreated}): every signup path (web, embedded, bazar, the review endpoint) calls it in
 *       the transaction that creates the tenant. With {@code TRACED_BILLING_TRIAL_ENABLED} on, the tenant gets a
 *       {@code trialing} row ending at {@link BillingLaunch#trialEndsAt} — the paid start date the announcement
 *       promised, at 00:00 Cairo. No ledger row (decision 7). Under a savepoint: a trial problem never fails a signup.</li>
 *   <li><b>Claim</b> ({@link #claimShop}): the first Shopify link of a shop (the store row's insert — embedded signup and
 *       the pending link both go through {@code ShopifyOAuthService.insertStoreInCurrentTransaction}) claims its
 *       {@code *.myshopify.com} domain in {@code billing_trial_claims}, whatever the switches say. A domain another
 *       tenant already claimed ends this tenant's trial NOW ({@code shop_already_claimed}, ledger
 *       {@code trial_forfeited}). Never for the demo tenant or a simulated-courier review tenant. Savepoint too.</li>
 *   <li><b>The bar</b> ({@link #forMe}): /me {@code billingTrial} for the owner (with "Choose a plan") and managers
 *       (without); workers nothing. While it is present the paid plans announcement is left out of /me for the whole
 *       tenant (one bar). Dismissible per user; back 7, 3 and 1 days before the paid start date.</li>
 * </ul>
 * The end (→ Free, keep step 7 days later) is {@link BillingTrialEndService}; the reminder emails
 * {@link BillingTrialReminderService}.
 */
@Component
public class BillingTrials {

    private static final Logger log = LoggerFactory.getLogger(BillingTrials.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    public static final String ME_KEY = "billingTrial";
    /** The bar comes back this many days before the paid start date after a dismiss. */
    static final int[] RETURN_DAYS_BEFORE = {7, 3, 1};
    static final Pattern SHOP = Pattern.compile("^[a-z0-9][a-z0-9-]*\\.myshopify\\.com$");

    /** A running trial: its end (00:00 Cairo of the paid start date) and that date. */
    public record Trial(UUID subscriptionId, Instant endsAt, LocalDate paidStartDate) {
        public LocalDate lastDay() {
            return paidStartDate.minusDays(1);
        }

        public long daysLeft(LocalDate today) {
            return ChronoUnit.DAYS.between(today, paidStartDate);
        }
    }

    private final JdbcTemplate jdbc;
    private final BillingTrialSettings settings;
    private final BillingRollout rollout;
    private final PaidPlansAnnouncement announcement;
    private final TransactionTemplate nested;
    private Clock clock;

    public BillingTrials(JdbcTemplate jdbc, BillingTrialSettings settings, BillingRollout rollout,
                         PaidPlansAnnouncement announcement, PlatformTransactionManager txm, Clock clock) {
        this.jdbc = jdbc;
        this.settings = settings;
        this.rollout = rollout;
        this.announcement = announcement;
        this.nested = new TransactionTemplate(txm);
        this.nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        this.clock = clock;
    }

    /** Tests only. */
    public void setClock(Clock clock) {
        this.clock = clock;
    }

    public BillingTrialSettings settings() {
        return settings;
    }

    // ── start ───────────────────────────────────────────────────────────────────

    /**
     * Inside the signup transaction (tenant context = the new tenant): the trial row, when the switch is on. The end is
     * {@link BillingLaunch#trialEndsAt} of the tenant's own {@code created_at} — never computed another way.
     */
    public void onTenantCreated(UUID tenantId) {
        if (!settings.enabled()) return;
        try {
            nested.executeWithoutResult(s -> {
                if (!BillingRollout.includedTenant(jdbc, tenantId)) return;
                Instant end = BillingLaunch.trialEndsAt(jdbc, tenantId);
                if (end == null) return;
                UUID id = new BillingSubscriptionWriter(jdbc).startTrial(tenantId, end);
                if (id != null) log.info("billing trial started tenant={} ends_at={}", tenantId, end);
            });
        } catch (RuntimeException e) {
            log.warn("billing trial: not started (the signup goes on) tenant={} error={}", tenantId,
                e.getClass().getSimpleName());
        }
    }

    // ── claim ───────────────────────────────────────────────────────────────────

    /** The outcome of a claim (tests and logs). */
    public enum Claim { CLAIMED, ALREADY_OURS, FORFEITED, CLAIMED_ELSEWHERE, SKIPPED }

    /**
     * Inside the transaction that inserted the tenant's store row (tenant context = that tenant): claims the shop's
     * domain for this tenant. Recorded whatever the trial switches say. Another tenant's claim → this tenant's running
     * trial ends now.
     */
    public Claim claimShop(UUID tenantId, String shopDomain) {
        String shop = shopDomain == null ? "" : shopDomain.strip().toLowerCase(Locale.ROOT);
        if (!SHOP.matcher(shop).matches()) return Claim.SKIPPED;
        try {
            Claim c = nested.execute(s -> claimInTx(tenantId, shop));
            return c == null ? Claim.SKIPPED : c;
        } catch (RuntimeException e) {
            log.warn("billing trial: shop claim not recorded (the link goes on) tenant={} error={}", tenantId,
                e.getClass().getSimpleName());
            return Claim.SKIPPED;
        }
    }

    /** The key of a purged tenant's surviving claim (V292 billing_trial_claim_tombstones): sha256 hex of the shop. */
    static String shopHash(String shop) {
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256")
                .digest(shop.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(d);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private Claim claimInTx(UUID tenantId, String shop) {
        if (!BillingRollout.includedTenant(jdbc, tenantId)) return Claim.SKIPPED;   // demo / review never claim
        // A4a (D5): a purged tenant's claim survives as sha256(shop domain) — that shop already had its trial.
        Boolean tombstoned = jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM billing_trial_claim_tombstones WHERE shop_hash = ?)", Boolean.class,
            shopHash(shop));
        if (!Boolean.TRUE.equals(tombstoned)) {
            List<UUID> inserted = jdbc.queryForList("""
                    INSERT INTO billing_trial_claims (shop_domain, tenant_id) VALUES (?, ?)
                    ON CONFLICT (shop_domain) DO NOTHING RETURNING tenant_id
                    """, UUID.class, shop, tenantId);
            if (!inserted.isEmpty()) {
                log.info("billing trial claim recorded tenant={} shop={}", tenantId, shop);
                return Claim.CLAIMED;
            }
            // RLS shows only this tenant's own claims: visible = ours; invisible = another tenant's.
            Integer own = jdbc.queryForObject("SELECT count(*) FROM billing_trial_claims WHERE shop_domain = ?",
                Integer.class, shop);
            if (own != null && own > 0) return Claim.ALREADY_OURS;
        }
        List<UUID> subs = jdbc.queryForList(
            "SELECT id FROM billing_subscriptions WHERE tenant_id = ? AND state = 'trialing' FOR UPDATE", UUID.class,
            tenantId);
        if (subs.isEmpty() || !new BillingSubscriptionWriter(jdbc).forfeitTrial(tenantId)) {
            log.info("billing trial: shop already claimed by another tenant, no trial running tenant={} shop={}",
                tenantId, shop);
            return Claim.CLAIMED_ELSEWHERE;
        }
        ObjectNode det = JSON.createObjectNode();
        det.put("reason", "shop_already_claimed");
        jdbc.update("INSERT INTO billing_events (tenant_id, subscription_id, type, actor_type, details) "
            + "VALUES (?, ?, 'trial_forfeited', 'system', ?::jsonb)", tenantId, subs.get(0), det.toString());
        log.info("billing trial forfeited: shop already had a trial tenant={} shop={}", tenantId, shop);
        return Claim.FORFEITED;
    }

    // ── reads ───────────────────────────────────────────────────────────────────

    /**
     * The tenant's running trial (switch on, a real merchant, a {@code trialing} row whose end is still ahead), or
     * null. Caller's transaction + tenant context. Does not ask BillingRollout.
     */
    public Trial running(UUID tenantId) {
        if (!settings.enabled() || !BillingRollout.includedTenant(jdbc, tenantId)) return null;
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT id, trial_ends_at FROM billing_subscriptions WHERE tenant_id = ? AND state = 'trialing'", tenantId);
        if (rows.isEmpty() || rows.get(0).get("trial_ends_at") == null) return null;
        Instant end = instant(rows.get(0).get("trial_ends_at"));
        if (!clock.instant().isBefore(end)) return null;
        return new Trial((UUID) rows.get(0).get("id"), end, end.atZone(BillingLaunch.CAIRO).toLocalDate());
    }

    /** The running trial when the owner can act on it (billing on for the tenant) — the bar and the reminders. */
    public Trial barTrial(UUID tenantId) {
        Trial t = running(tenantId);
        return t != null && rollout.on(tenantId) ? t : null;
    }

    /** Days left in a running trial, today in Cairo (the same count as /me's {@code billingTrial.daysLeft}). */
    public long daysLeft(Trial t) {
        return t.daysLeft(BillingLaunch.today(clock));
    }

    /** /me {@code billingTrial} for this user, or null (no bar trial, or a worker). */
    public Map<String, Object> forMe(UUID tenantId, UUID userId, String role) {
        boolean owner = "owner".equals(role);
        if (!owner && !"manager".equals(role)) return null;
        Trial t = barTrial(tenantId);
        if (t == null) return null;
        LocalDate today = BillingLaunch.today(clock);
        Instant dismissed = announcement.trialBarDismissedAt(tenantId, userId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("trialEndsAt", t.endsAt().toString());
        out.put("paidStartDate", t.paidStartDate().toString());
        out.put("lastDay", t.lastDay().toString());
        out.put("daysLeft", t.daysLeft(today));
        out.put("showBar", showBar(t.paidStartDate(), today,
            dismissed == null ? null : dismissed.atZone(BillingLaunch.CAIRO).toLocalDate()));
        out.put("canChoosePlan", owner);
        return out;
    }

    /** Never dismissed, or dismissed before the latest return day (7 / 3 / 1 days before the date) that has begun. */
    static boolean showBar(LocalDate paidStartDate, LocalDate today, LocalDate dismissedOn) {
        if (!today.isBefore(paidStartDate)) return false;
        if (dismissedOn == null) return true;
        LocalDate latestReturn = null;
        for (int d : RETURN_DAYS_BEFORE) {
            LocalDate day = paidStartDate.minusDays(d);
            if (!day.isAfter(today) && (latestReturn == null || day.isAfter(latestReturn))) latestReturn = day;
        }
        return latestReturn != null && dismissedOn.isBefore(latestReturn);
    }

    /**
     * POST /me/billing-trial {action: bar_dismissed}: records the caller's dismiss. 400 for any other body, 403 for a
     * worker, 404 when the tenant has no bar trial now.
     */
    @Transactional
    public Map<String, Object> recordBarDismissed(UUID userId, String role, Map<String, Object> body) {
        UUID tenantId = TenantContext.require();
        if (body == null || body.size() != 1 || !"bar_dismissed".equals(body.get("action"))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "action must be bar_dismissed");
        }
        if (!"owner".equals(role) && !"manager".equals(role)) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        if (barTrial(tenantId) == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        announcement.recordTrialBarDismissed(tenantId, userId, clock.instant());
        return forMe(tenantId, userId, role);
    }

    /**
     * GET /billing's trial keys (caller's transaction + tenant context): {@code trial} {trialEndsAt, paidStartDate,
     * lastDay, daysLeft} while a trial runs; {@code noTrial: "shop_already_claimed"} when the shop had one already;
     * {@code beforePaidStart} {paidStartDate} for a tenant with no row before its date (unlimited until then).
     * {@code trialEnded: true} when a trialing row is past its end (the job hasn't moved it yet — it is Free).
     */
    public Map<String, Object> overview(UUID tenantId) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT state, trial_ends_at, trial_end_reason FROM billing_subscriptions WHERE tenant_id = ?", tenantId);
        LocalDate today = BillingLaunch.today(clock);
        if (rows.isEmpty()) {
            LocalDate date = BillingLaunch.paidStartDate(jdbc, tenantId);
            if (date != null && today.isBefore(date)) out.put("beforePaidStart", Map.of("paidStartDate", date.toString()));
            return out;
        }
        Map<String, Object> r = rows.get(0);
        if ("trialing".equals(r.get("state")) && r.get("trial_ends_at") != null) {
            Instant end = instant(r.get("trial_ends_at"));
            if (clock.instant().isBefore(end)) {
                LocalDate date = end.atZone(BillingLaunch.CAIRO).toLocalDate();
                Trial t = new Trial(null, end, date);
                Map<String, Object> trial = new LinkedHashMap<>();
                trial.put("trialEndsAt", end.toString());
                trial.put("paidStartDate", date.toString());
                trial.put("lastDay", t.lastDay().toString());
                trial.put("daysLeft", t.daysLeft(today));
                out.put("trial", trial);
            } else {
                out.put("trialEnded", true);
            }
        }
        if ("free".equals(r.get("state")) && "shop_already_claimed".equals(r.get("trial_end_reason"))) {
            out.put("noTrial", "shop_already_claimed");
        }
        return out;
    }

    static Instant instant(Object v) {
        if (v instanceof Timestamp t) return t.toInstant();
        if (v instanceof OffsetDateTime o) return o.toInstant();
        if (v instanceof Instant i) return i;
        throw new IllegalStateException("unexpected timestamp type");
    }
}
