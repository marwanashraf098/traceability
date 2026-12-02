package com.traceability.billing.receipt;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Kashier S5b — one receipt as stored in {@code billing_receipts} (the snapshot). The ONLY input of
 * {@link BillingReceiptEmail}: it carries no card token, agreement id or Kashier body — there is nothing secret here to
 * leak into an email.
 */
public record Receipt(UUID id, UUID tenantId, String receiptNumber, String mode, String kind, OffsetDateTime paidAt,
                      String planCode, String interval, OffsetDateTime periodStart, OffsetDateTime periodEnd,
                      long amountMinor, String currency, String cardBrand, String cardLast4, String paymentReference,
                      String billedTo) {

    public boolean test() {
        return "test".equals(mode);
    }

    /** The SELECT list that {@link #from} reads. */
    static final String COLUMNS = """
            id, tenant_id, receipt_number, mode, kind, paid_at, plan_code, interval, period_start, period_end,
            amount_minor, currency, card_brand, card_last4, payment_reference, billed_to
            """;

    static Receipt from(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Receipt(rs.getObject("id", UUID.class), rs.getObject("tenant_id", UUID.class),
                rs.getString("receipt_number"), rs.getString("mode"), rs.getString("kind"),
                rs.getObject("paid_at", OffsetDateTime.class), rs.getString("plan_code"), rs.getString("interval"),
                rs.getObject("period_start", OffsetDateTime.class), rs.getObject("period_end", OffsetDateTime.class),
                rs.getLong("amount_minor"), rs.getString("currency"), rs.getString("card_brand"),
                rs.getString("card_last4"), rs.getString("payment_reference"), rs.getString("billed_to"));
    }
}
