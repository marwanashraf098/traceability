package com.traceability.billing.receipt;

import com.traceability.tenancy.TenantContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Kashier S5b — the owner's payment history (Settings › Billing): the tenant's first-payment and renewal charge
 * attempts, newest first, under RLS (the caller's tenant only). Status: succeeded → paid; declined → declined;
 * failed → not_charged; pending / failed_ambiguous / needs_review → processing. A first-payment attempt shows only once
 * it was paid, declined or is under review — an abandoned / expired / never-created checkout charged nothing and is
 * hidden. Past charges (before receipts existed) show with no receipt number. Never a card token, agreement id,
 * reference or Kashier code.
 */
@Component
public class BillingPaymentHistory {

    public static final int DEFAULT_SIZE = 20;
    public static final int MAX_SIZE = 50;

    static final String VISIBLE_SQL = """
            a.kind = 'renewal'
            OR (a.kind IN ('first', 'recovery', 'proration') AND a.status IN ('succeeded', 'declined', 'needs_review', 'failed_ambiguous'))
            OR (a.kind = 'card_verify' AND a.status = 'succeeded')
            """;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    public BillingPaymentHistory(JdbcTemplate jdbc, PlatformTransactionManager txm) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txm);
    }

    public Map<String, Object> page(int page, int size) {
        UUID tenantId = TenantContext.require();
        int p = Math.max(0, page);
        int n = size <= 0 ? DEFAULT_SIZE : Math.min(size, MAX_SIZE);
        return tx.execute(s -> {
            List<Map<String, Object>> rows = jdbc.query("""
                    SELECT a.id, a.kind, a.status, a.mode, a.amount_minor, a.currency, a.created_at, a.settled_at, a.charged_back_at,
                           COALESCE(p.plan_code, a.plan_code) AS plan_code, COALESCE(p.interval, a.interval) AS interval,
                           COALESCE(p.period_start, a.covers_from) AS period_start,
                           COALESCE(p.period_end, a.covers_to) AS period_end,
                           COALESCE(r.card_brand, pm.brand) AS brand, COALESCE(r.card_last4, pm.last4) AS last4,
                           r.receipt_number
                      FROM billing_charge_attempts a
                      LEFT JOIN billing_periods p ON p.id = a.period_id AND p.tenant_id = a.tenant_id
                      LEFT JOIN billing_receipts r ON r.attempt_id = a.id AND r.tenant_id = a.tenant_id
                      LEFT JOIN LATERAL (""" + BillingReceipts.CARD_SQL + """
                           ) pm ON true
                     WHERE a.tenant_id = ? AND (""" + VISIBLE_SQL + """
                           )
                     ORDER BY a.created_at DESC, a.id DESC
                     LIMIT ? OFFSET ?
                    """, (rs, i) -> row(rs), tenantId, n + 1, (long) p * n);
            boolean more = rows.size() > n;
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("payments", more ? new ArrayList<>(rows.subList(0, n)) : rows);
            out.put("page", p);
            out.put("size", n);
            out.put("hasMore", more);
            return out;
        });
    }

    private static Map<String, Object> row(java.sql.ResultSet rs) throws java.sql.SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        OffsetDateTime settled = rs.getObject("settled_at", OffsetDateTime.class);
        OffsetDateTime created = rs.getObject("created_at", OffsetDateTime.class);
        m.put("id", rs.getObject("id", UUID.class).toString());
        m.put("date", (settled != null ? settled : created).toInstant().toString());
        m.put("kind", rs.getString("kind"));
        m.put("planCode", rs.getString("plan_code"));
        m.put("interval", rs.getString("interval"));
        OffsetDateTime ps = rs.getObject("period_start", OffsetDateTime.class);
        OffsetDateTime pe = rs.getObject("period_end", OffsetDateTime.class);
        if (ps != null && pe != null) {
            LocalDate from = ReceiptFormat.cairoDate(ps);
            m.put("periodFrom", from.toString());
            m.put("periodTo", ReceiptFormat.periodLastDay(ps, pe).toString());
        }
        m.put("amountMinor", rs.getLong("amount_minor"));
        m.put("currency", rs.getString("currency"));
        String brand = rs.getString("brand");
        String last4 = rs.getString("last4");
        if (brand != null || last4 != null) {
            Map<String, Object> card = new LinkedHashMap<>();
            if (brand != null) card.put("brand", brand);
            if (last4 != null) card.put("last4", last4);
            m.put("card", card);
        }
        // S6a: a charge the bank reversed (recorded by ops) shows as charged back.
        m.put("status", rs.getObject("charged_back_at") != null ? "charged_back" : status(rs.getString("status")));
        String number = rs.getString("receipt_number");
        if (number != null) m.put("receiptNumber", number);
        m.put("test", "test".equals(rs.getString("mode")));
        return m;
    }

    static String status(String attemptStatus) {
        return switch (attemptStatus) {
            case "succeeded" -> "paid";
            case "declined" -> "declined";
            case "failed", "expired" -> "not_charged";
            default -> "processing";
        };
    }
}
