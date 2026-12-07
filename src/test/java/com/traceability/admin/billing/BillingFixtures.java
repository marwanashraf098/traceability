package com.traceability.admin.billing;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** Test builders for A5a's pure tests ({@link BillingFacts.Core} has many fields). */
final class BillingFixtures {

    private BillingFixtures() {}

    static AdminBillingSettings settings(String mode) {
        return settings(mode, false);
    }

    /** Renewals on; {@code renewalsDryRun} as given (billing's own settings bean, as in the app). */
    static AdminBillingSettings settings(String mode, boolean renewalsDryRun) {
        return settings(mode, true, renewalsDryRun);
    }

    static AdminBillingSettings settings(String mode, boolean renewalsEnabled, boolean renewalsDryRun) {
        return new AdminBillingSettings(mode, new com.traceability.billing.renewal.BillingRenewalSettings(
                renewalsEnabled, renewalsDryRun, 900, 300, 86_400, 3),
                true, false, 6, true, true, false, false);
    }

    static final class S {
        String state = "active", plan = "plus", interval = "month", mode = "live", cancelSource, scheduled, schedInt;
        Integer version = 1;
        Long amount = 99_900L;
        Instant start, end, trialEnds, pastDueSince, downgradedAt;
        boolean cancelAtEnd;

        S state(String v) { state = v; return this; }
        S plan(String p, String i, long a) { plan = p; interval = i; amount = a; return this; }
        S mode(String v) { mode = v; return this; }
        S end(Instant v) { end = v; return this; }
        S trialEnds(Instant v) { trialEnds = v; return this; }
        S pastDue(Instant v) { state = "past_due"; pastDueSince = v; return this; }
        S cancelAtEnd() { cancelAtEnd = true; return this; }
        S cancelSource(String v) { cancelSource = v; return this; }
        S downgraded(Instant v) { downgradedAt = v; return this; }
        S scheduled(String p, String i) { scheduled = p; schedInt = i; return this; }

        BillingFacts.Subscription build() {
            return new BillingFacts.Subscription(state, plan, interval, version, mode, amount, start, end, trialEnds,
                    null, cancelAtEnd, cancelSource, scheduled, schedInt, pastDueSince, downgradedAt);
        }
    }

    static final class C {
        Instant at = Instant.now();
        String mode = "live", paidMonth, skip, held;
        BillingFacts.Subscription sub;
        long paidLive, paidTest, failed7d, failed1h, reached24h, stuckPending, ambiguous, needsReview, webhooks24h,
                problems24h, pendingOld, holdProblems, noticesFailed, receiptsFailed, cardChecksStuck;
        Instant oldestStuck, oldestCardCheck;
        boolean renewalAttempted;
        List<String> kinds = new ArrayList<>();

        C sub(S s) { sub = s.build(); return this; }
        C at(Instant v) { at = v; return this; }
        C paid(String month, long live, long test) { paidMonth = month; paidLive = live; paidTest = test; return this; }
        C failed(long d7, long h1) { failed7d = d7; failed1h = h1; return this; }
        C reached(long v) { reached24h = v; return this; }
        C stuck(long pending, long amb, long review, Instant oldest) {
            stuckPending = pending; ambiguous = amb; needsReview = review; oldestStuck = oldest; return this;
        }
        C webhooks(long received, long problems, long pending) {
            webhooks24h = received; problems24h = problems; pendingOld = pending; return this;
        }
        C renewalAttempted() { renewalAttempted = true; return this; }
        C skip(String v) { skip = v; return this; }
        C held(String v) { held = v; return this; }
        C holdProblems(long v) { holdProblems = v; return this; }
        C noticesFailed(long n, String... k) { noticesFailed = n; kinds = List.of(k); return this; }
        C receiptsFailed(long v) { receiptsFailed = v; return this; }
        C cardChecksStuck(long n, Instant oldest) { cardChecksStuck = n; oldestCardCheck = oldest; return this; }

        BillingFacts.Core build() {
            return new BillingFacts.Core(at, mode, sub, null, null, paidMonth, paidLive, paidTest, failed7d, failed1h,
                    reached24h, stuckPending, ambiguous, needsReview, oldestStuck, webhooks24h, problems24h, pendingOld,
                    renewalAttempted, skip, held, holdProblems, noticesFailed, kinds, receiptsFailed, cardChecksStuck,
                    oldestCardCheck);
        }
    }
}
