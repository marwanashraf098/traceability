package com.traceability.billing.webhook;

import org.jobrunr.jobs.annotations.Job;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Kashier S3 — JobRunr entry for one webhook read-back ({@link KashierWebhookVerifier#verify}). Arguments: the event
 * row id and its tenant id only — never a body, token or key. Idempotent (the result is written once, guarded by
 * verify_result = 'pending'; the Kashier call is a read), so JobRunr may retry it: a Kashier failure throws and is
 * retried 3 times; a row still 'pending' after that is re-enqueued by {@link KashierWebhookSweepJob}.
 */
@Component
public class KashierWebhookVerifyJob {

    private final KashierWebhookVerifier verifier;

    public KashierWebhookVerifyJob(KashierWebhookVerifier verifier) {
        this.verifier = verifier;
    }

    @Job(name = "Kashier webhook read-back — event %0", retries = 3)
    public void verify(UUID eventId, UUID tenantId) {
        verifier.verify(eventId, tenantId);
    }
}
