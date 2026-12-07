package com.traceability.admin;

import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Super admin A5a — every key path the snapshot may store for billing ({@code billing} = BillingFacts.Core,
 * {@code billingUsage} = BillingFacts.Usage). Counts, dates, plan codes, Kashier's short result codes and the card's
 * brand + last 4 — never a token, agreement id, order reference, transaction id, session URL, receipt "billed to" or
 * payment reference. Used by AdminSnapshotHttpAppUserTest.p1 and AdminSubscriptionsHttpAppUserTest.p1.
 */
final class BillingSnapshotPaths {

    private BillingSnapshotPaths() {}

    static final Set<String> ALLOWED = Stream.concat(
            Stream.of("at", "mode",
                    "subscription.state", "subscription.planCode", "subscription.interval", "subscription.planVersion",
                    "subscription.mode", "subscription.amountMinor", "subscription.currentPeriodStart",
                    "subscription.currentPeriodEnd", "subscription.trialEndsAt", "subscription.trialEndReason",
                    "subscription.cancelAtPeriodEnd", "subscription.cancelSource", "subscription.scheduledPlanCode",
                    "subscription.scheduledInterval", "subscription.pastDueSince", "subscription.downgradedAt",
                    "card.brand", "card.last4", "card.mode",
                    "lastCharge.kind", "lastCharge.status", "lastCharge.mode", "lastCharge.amountMinor", "lastCharge.at",
                    "lastCharge.code",
                    "paidMonth", "paidMonthLiveMinor", "paidMonthTestMinor", "failed7d", "failed1h", "reached24h",
                    "stuckPending", "ambiguous", "needsReview", "oldestStuckAt", "webhooks24h", "webhookProblems24h",
                    "webhooksPendingOld", "renewalAttempted", "renewalSkipReason", "downgradeHeldReason",
                    "planHoldProblems", "noticesFailed", "noticeKindsFailed[]", "receiptsFailed",
                    "cardChecksStuck", "oldestCardCheckAt")
                    .map(k -> "billing." + k),
            Stream.of("at", "billingOn", "effectivePlan", "source", "piecesLimit", "usersLimit", "locationsLimit",
                    "pieces", "users", "locations", "planHeldPieces", "refusing")
                    .map(k -> "billingUsage." + k))
            .collect(Collectors.toUnmodifiableSet());
}
