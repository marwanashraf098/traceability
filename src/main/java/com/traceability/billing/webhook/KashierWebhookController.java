package com.traceability.billing.webhook;

import com.traceability.billing.kashier.KashierConfig;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Map;

/**
 * Kashier S3 — {@code POST /api/v1/billing/kashier/webhook}. Public (SecurityConfig permitAll; no JWT, no cookie, no
 * CSRF). Billing off everywhere → 404 from {@link KashierWebhookOffFilter} before this runs. The body is read here as
 * raw bytes, capped at {@link #MAX_BODY_BYTES}; everything else is {@link KashierWebhookReceiver}. Always 200 once
 * the request got here — a refused delivery (bad signature, unknown reference, too big) must not make Kashier retry.
 * Never calls Kashier.
 */
@RestController
public class KashierWebhookController {

    private static final Logger log = LoggerFactory.getLogger(KashierWebhookController.class);

    public static final int MAX_BODY_BYTES = 64 * 1024;
    public static final String SIGNATURE_HEADER = "x-kashier-signature";

    private final KashierWebhookReceiver receiver;

    public KashierWebhookController(KashierWebhookReceiver receiver) {
        this.receiver = receiver;
    }

    @PostMapping(KashierConfig.WEBHOOK_PATH)
    public ResponseEntity<Map<String, String>> receive(HttpServletRequest request) {
        byte[] body;
        try {
            body = readCapped(request.getInputStream());
        } catch (IOException e) {
            log.info("kashier webhook rejected reason=unreadable_body");
            return ResponseEntity.ok(Map.of("received", "true"));
        }
        if (body == null) {
            log.info("kashier webhook rejected reason=too_large");
            return ResponseEntity.ok(Map.of("received", "true"));
        }
        receiver.receive(body, request.getHeader(SIGNATURE_HEADER));
        return ResponseEntity.ok(Map.of("received", "true"));
    }

    /** At most {@link #MAX_BODY_BYTES}; null when the body is larger (stops reading at the cap + 1). */
    static byte[] readCapped(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(4096);
        byte[] buf = new byte[8192];
        int total = 0;
        int n;
        while ((n = in.read(buf, 0, Math.min(buf.length, MAX_BODY_BYTES + 1 - total))) > 0) {
            out.write(buf, 0, n);
            total += n;
            if (total > MAX_BODY_BYTES) return null;
        }
        return out.toByteArray();
    }
}
