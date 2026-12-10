package com.traceability.billing.kashier;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.channels.UnresolvedAddressException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Kashier client (S2) — self-contained, no callers yet. Every call:
 * <ul>
 *   <li>is exactly ONE HTTP attempt on its own {@link HttpClient} — no Resilience4j, no retry loop, no redirect
 *       following; explicit connect / read timeouts ({@code KASHIER_CONNECT_TIMEOUT} / {@code KASHIER_READ_TIMEOUT});</li>
 *   <li>refuses to run inside a DB transaction (nothing may hold a connection across a Kashier call);</li>
 *   <li>sanitizes the response ({@link KashierSanitizer}) before anything is logged; logs only the operation,
 *       outcome, HTTP status and Kashier's code at INFO, the sanitized body at DEBUG; never a request body, a key,
 *       a token or a URL that carries one;</li>
 *   <li>takes its hosts from the mode ({@link KashierMode}) and its webhook / redirect URLs from configuration —
 *       never from a request.</li>
 * </ul>
 * Kashier facts encoded here (test spike 2026-11-30): a renewal charge uses interactionSource CONTAUTH (RECURRING is
 * refused on renewals); a reference that failed replays its failure, so every charge ATTEMPT needs a new
 * merchantOrderId; the token-list endpoints don't work and are not implemented.
 */
public class KashierClient {

    private static final Logger log = LoggerFactory.getLogger(KashierClient.class);

    public static final String CURRENCY = "EGP";

    /** A charge / refund outcome. */
    public enum Outcome {
        /** status SUCCESS and code 00. */
        SUCCEEDED,
        /** A definite failure: Kashier said FAILURE, or refused the request (4xx). Nothing was charged. */
        DECLINED,
        /** The connection was never made — nothing reached Kashier. */
        NOT_SENT,
        /** It may have happened: timeout, 5xx, unreadable 2xx, k_timeout / TIMED_OUT / UNKNOWN / SUBMITTED / PENDING.
         *  Never re-send — look the order up by its exact reference. */
        AMBIGUOUS
    }

    /** What {@link #createSession} sends besides the configured URLs. {@code expireAt} must be in the future. */
    public record SessionRequest(KashierAmount amount, String merchantOrderId, String customerReference,
                                 String customerEmail, Instant expireAt, String description) {}

    /** The hosted page to send the owner to — nothing else from Kashier's answer leaves the client. */
    public record Session(String sessionId, URI sessionUrl) {}

    /**
     * The saved card Traced charges on renewal. From {@link #getSessionPayment} only (never the webhook). Encrypt at
     * rest (BillingCardCipher); never log it, never put it in a job argument — {@link #toString()} prints nothing.
     */
    public record CardCredentials(String cardToken, String agreementId) {
        public CardCredentials {
            if (cardToken == null || cardToken.isBlank() || agreementId == null || agreementId.isBlank()) {
                throw new IllegalArgumentException("card token and agreement id are required");
            }
        }

        @Override
        public String toString() {
            return "CardCredentials[redacted]";
        }
    }

    /** A session's payment. {@code credentials} is null when Kashier returned no token or no agreement id. */
    public record SessionPayment(String status, Long amountMinor, String merchantOrderId, String kashierOrderId,
                                 String transactionId, String cardBrand, String cardLast4,
                                 CardCredentials credentials, Integer expMonth, Integer expYear) {
        /** S4's shape (no card expiry). */
        public SessionPayment(String status, Long amountMinor, String merchantOrderId, String kashierOrderId,
                              String transactionId, String cardBrand, String cardLast4, CardCredentials credentials) {
            this(status, amountMinor, merchantOrderId, kashierOrderId, transactionId, cardBrand, cardLast4, credentials,
                    null, null);
        }
    }

    /**
     * S5 — the card expiry as Kashier's session read-back carries it ({@code sourceOfFunds.expiryMonth} "06",
     * {@code expiryYear} "27", 2-digit strings, confirmed in test 2026-12-02). Returns {month, year} or null when absent
     * or out of range. A 2-digit year is 2000 + yy; a 4-digit one is taken as is.
     */
    static int[] expiry(String month, String year) {
        if (month == null || year == null) return null;
        try {
            int m = Integer.parseInt(month.trim());
            String ys = year.trim();
            int y = Integer.parseInt(ys);
            if (ys.length() <= 2) y += 2000;
            if (m < 1 || m > 12 || y < 2000 || y > 2100) return null;
            return new int[] {m, y};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** A charge or refund. {@code status} / {@code code} are Kashier's, already reduced to safe tokens. */
    public record PaymentResult(Outcome outcome, int httpStatus, String status, String code,
                                String kashierOrderId, String transactionId) {}

    public enum LookupOutcome { FOUND, NOT_FOUND, AMBIGUOUS }

    /** {@code amountMinor}: the transaction's own amount (pay = charged, refund = refunded); null when absent. */
    public record OrderTransaction(String operation, String status, String code, String transactionId,
                                   Long amountMinor) {}

    /** {@code status}: CAPTURED / FAILED / … (Kashier's order status). */
    public record OrderInfo(String merchantOrderId, String kashierOrderId, String status, Long amountMinor,
                            String currency, Long capturedMinor, Long refundedMinor,
                            List<OrderTransaction> transactions) {}

    /** {@code order} is set only when FOUND. AMBIGUOUS = more than one exact match, or the search was cut short. */
    public record OrderLookup(LookupOutcome outcome, OrderInfo order) {}

    public enum DeleteOutcome { DELETED, REJECTED, NOT_SENT, AMBIGUOUS }

    public record DeleteResult(DeleteOutcome outcome, int httpStatus, String code) {}

    private static final Set<String> AMBIGUOUS_STATUSES = Set.of("PENDING", "SUBMITTED", "UNKNOWN", "TIMED_OUT",
            "TIMEOUT", "INITIATED", "PROCESSING");
    private static final Set<String> AMBIGUOUS_CODES = Set.of("k_timeout", "timed_out", "timeout", "unknown",
            "server_error");
    private static final Pattern SAFE_CODE = Pattern.compile("[A-Za-z0-9_.:-]{1,40}");
    private static final Pattern SAFE_ID = Pattern.compile("[A-Za-z0-9_.:-]{1,128}");
    private static final int SEARCH_LIMIT = 50;
    /** The card agreement's life (expiryDate = 31 Dec of the year this far ahead). */
    static final int AGREEMENT_YEARS = 5;
    /** Pay / refund: what {@code response.status} says when the operation went through. */
    private static final Set<String> PAY_DONE = Set.of("CAPTURED");
    private static final Set<String> REFUND_DONE = Set.of("REFUNDED", "PARTIALLY_REFUNDED");

    private final KashierConfig config;
    private final URI apiBase;
    private final URI fepBase;
    private final HttpClient http;
    private final ObjectMapper mapper = new ObjectMapper();

    /** Hosts from the mode — the only production constructor. */
    public KashierClient(KashierConfig config) {
        this(config, URI.create(config.mode().apiBase()), URI.create(config.mode().fepBase()));
    }

    /** Tests: a stub server in place of both hosts. */
    KashierClient(KashierConfig config, URI apiBase, URI fepBase) {
        this.config = config;
        this.apiBase = apiBase;
        this.fepBase = fepBase;
        this.http = HttpClient.newBuilder()
                .connectTimeout(config.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    // ── sessions ─────────────────────────────────────────────────────────────────

    /**
     * POST {api}/v3/payment/sessions — the hosted card page for the first payment: saveCard forced, a MONTHLY
     * RECURRING agreement, 3DS on, interactionSource RECURRING, the configured webhook and redirect URLs (without the
     * card-saving fields while KASHIER_SAVE_CARD_ENABLED is false). Returns
     * only the session id ({@code _id}) and its URL (must be https on kashier.io). Throws {@link KashierException}.
     */
    public Session createSession(SessionRequest r) {
        String op = "createSession";
        requireNoTransaction(op);
        byte[] body = json(sessionBody(r));
        HttpRequest req = HttpRequest.newBuilder(apiBase.resolve("/v3/payment/sessions"))
                .timeout(config.readTimeout())
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header("Authorization", config.secretKey())
                .header("api-key", config.paymentApiKey())
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        Raw raw = send(op, req);
        JsonNode root = requireOk(op, raw);
        JsonNode n = root.hasNonNull("_id") ? root : root.path("data");
        String id = text(n, "_id");
        String url = text(n, "sessionUrl");
        URI sessionUrl = kashierHttpsUrl(url);
        if (id == null || !SAFE_ID.matcher(id).matches() || sessionUrl == null) {
            logOutcome(op, "AMBIGUOUS", raw.status, "no_session");
            throw new KashierException(op, KashierException.Kind.AMBIGUOUS, raw.status, "no_session");
        }
        logOutcome(op, "CREATED", raw.status, null);
        return new Session(id, sessionUrl);
    }

    /** The session body. Package-private for the request-shape test. */
    ObjectNode sessionBody(SessionRequest r) {
        if (r.expireAt() == null || !r.expireAt().isAfter(Instant.now())) {
            throw new IllegalArgumentException("expireAt must be in the future");
        }
        requireText("merchantOrderId", r.merchantOrderId());
        requireText("customerReference", r.customerReference());
        // Same fields as the spike's accepted save-card session (2026-11-30, E2) — nothing Kashier hasn't seen.
        ObjectNode b = mapper.createObjectNode();
        b.put("expireAt", DateTimeFormatter.ISO_INSTANT.format(r.expireAt()));
        b.put("maxFailureAttempts", 3);
        b.put("paymentType", "credit");
        b.put("amount", r.amount().toMajor());
        b.put("currency", CURRENCY);
        b.put("order", r.merchantOrderId());
        b.put("merchantOrderId", r.merchantOrderId());
        b.put("merchantId", config.merchantId());
        b.put("merchantRedirect", config.merchantRedirectUrl().toString());
        b.put("display", "en");
        b.put("type", "one-time");
        b.put("allowedMethods", "card");
        b.put("failureRedirect", true);
        if (r.description() != null && !r.description().isBlank()) b.put("description", r.description());
        b.put("serverWebhook", config.serverWebhookUrl().toString());
        b.put("enable3DS", true);
        ObjectNode customer = b.putObject("customer");   // Kashier: "customer" is required
        customer.put("reference", r.customerReference());
        if (r.customerEmail() != null && !r.customerEmail().isBlank()) customer.put("email", r.customerEmail());
        // KASHIER_SAVE_CARD_ENABLED=false: a plain one-time payment — no card saved, no agreement (the four fields
        // below are left out, everything above is unchanged).
        if (!config.saveCardEnabled()) return b;
        b.put("saveCard", "forced");
        b.put("retrieveSavedCard", false);
        b.put("interactionSource", "RECURRING");
        ObjectNode agreement = b.putObject("agreement");
        agreement.put("type", "RECURRING");
        agreement.put("amountVariability", "VARIABLE");
        agreement.put("paymentFrequency", "MONTHLY");
        agreement.put("expiryDate", r.expireAt().atZone(java.time.ZoneOffset.UTC).toLocalDate()
                .plusYears(AGREEMENT_YEARS).withMonth(12).withDayOfMonth(31).toString());
        agreement.put("minimumDaysBetweenPayments", 1);
        agreement.put("maximumAmountPerPayment", config.maxAmountMinor() / 100);
        // numberOfPayments is left out on purpose (S4, 2026-12-01): Kashier accepts a session without it, and a paid
        // session made without it still returns the card token + agreement id from the session-payment read.
        return b;
    }

    /**
     * GET {api}/v3/payment/sessions/{id}/payment — the session's payment, with the card token and agreement id
     * EXTRACTED from {@code data.sourceOfFunds} (the only place Traced takes them from). Throws {@link KashierException}.
     */
    public SessionPayment getSessionPayment(String sessionId) {
        String op = "getSessionPayment";
        requireNoTransaction(op);
        if (sessionId == null || !SAFE_ID.matcher(sessionId).matches()) {
            throw new IllegalArgumentException("sessionId has an unexpected shape");
        }
        HttpRequest req = HttpRequest.newBuilder(apiBase.resolve("/v3/payment/sessions/" + sessionId + "/payment"))
                .timeout(config.readTimeout())
                .header("Accept", "application/json")
                .header("Authorization", config.secretKey())
                .GET()
                .build();
        Raw raw = send(op, req);
        JsonNode root = requireOk(op, raw);
        JsonNode d = root.path("data").isObject() ? root.path("data") : root;
        JsonNode sof = d.path("sourceOfFunds");
        String status = upper(text(d, "status"));
        String token = text(sof, "cardDataToken");
        String agreementId = text(sof.path("agreement"), "id");
        // A failed save still issues a token + agreement id (spike E5) — useless; only a PAID session's card counts.
        CardCredentials creds = "PAID".equals(status) && token != null && agreementId != null
                ? new CardCredentials(token, agreementId) : null;
        JsonNode cardInfo = sof.path("cardInfo");
        String masked = firstText(cardInfo, "maskedCard");
        if (masked == null) masked = text(sof, "maskedCard");
        String brand = firstText(cardInfo, "cardBrand");
        if (brand == null) brand = text(sof, "cardBrand");
        String last4 = masked == null ? null : KashierSanitizer.last4(mapper.getNodeFactory().textNode(masked));
        String expM = text(sof, "expiryMonth");
        if (expM == null) expM = text(cardInfo, "expiryMonth");
        String expY = text(sof, "expiryYear");
        if (expY == null) expY = text(cardInfo, "expiryYear");
        int[] exp = expiry(expM, expY);
        SessionPayment p = new SessionPayment(
                status,
                amountOrNull(d.get("amount")),
                text(d, "merchantOrderId"),
                safeId(text(d, "orderId")),                       // = the webhook's kashierOrderId
                safeId(firstText(d, "transactionId", "targetTransactionId")),
                safeCode(brand),
                last4 == null || last4.equals("****") ? null : last4.substring(4),
                creds,
                exp == null ? null : exp[0],
                exp == null ? null : exp[1]);
        logOutcome(op, p.status() == null ? "NO_STATUS" : safeCode(p.status()), raw.status, null);
        return p;
    }

    // ── charges ──────────────────────────────────────────────────────────────────

    /**
     * POST {fep}/v3/orders/ — a renewal on the saved card: apiOperation PAY, the card token + agreement id, 3DS off,
     * interactionSource CONTAUTH (RECURRING is refused on renewals), Kashier-Hash with the customer reference.
     *
     * <p><b>One new {@code merchantOrderId} per ATTEMPT.</b> Kashier replays a failed reference's failure (and
     * refuses a paid one), so a retry with the same reference can never succeed. Never re-send after AMBIGUOUS —
     * look the order up with {@link #getOrderByReference}. Never retried here.
     */
    public PaymentResult payWithToken(String merchantOrderId, KashierAmount amount, CardCredentials card,
                                      String customerReference) {
        String op = "payWithToken";
        requireNoTransaction(op);
        requireText("merchantOrderId", merchantOrderId);
        requireText("customerReference", customerReference);
        if (card == null) throw new IllegalArgumentException("card is required");
        byte[] body = json(payBody(merchantOrderId, amount, card, customerReference));
        String hash = KashierSignatures.orderHashWithCustomer(config.paymentApiKey(), config.merchantId(),
                merchantOrderId, amount, CURRENCY, customerReference);
        HttpRequest req = HttpRequest.newBuilder(fepBase.resolve("/v3/orders/"))
                .timeout(config.readTimeout())
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header("Kashier-Hash", hash)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        PaymentResult r = classify(send(op, req), PAY_DONE);
        logOutcome(op, r.outcome().name(), r.httpStatus(), r.code());
        return r;
    }

    ObjectNode payBody(String merchantOrderId, KashierAmount amount, CardCredentials card, String customerReference) {
        ObjectNode b = mapper.createObjectNode();
        b.put("apiOperation", "PAY");
        b.put("merchantId", config.merchantId());
        ObjectNode order = b.putObject("order");
        order.put("reference", merchantOrderId);
        order.put("amount", amount.toMajor());
        order.put("currency", CURRENCY);
        ObjectNode pm = b.putObject("paymentMethod");
        pm.put("type", "CARD");
        ObjectNode c = pm.putObject("card");
        c.put("cardToken", card.cardToken());
        c.putObject("agreement").put("id", card.agreementId());
        c.put("enable3DS", false);
        b.putObject("customer").put("reference", customerReference);
        b.put("interactionSource", "CONTAUTH");
        // As the spike's accepted renewals sent them — the renewal's webhook goes to Traced.
        ObjectNode rec = b.putObject("reconciliation");
        rec.put("webhookUrl", config.serverWebhookUrl().toString());
        rec.put("redirect", false);
        b.put("serverWebhook", config.serverWebhookUrl().toString());
        return b;
    }

    /**
     * PUT {fep}/v3/orders/{kashierOrderId} — apiOperation REFUND with {@code transaction.amount} ALWAYS set (a refund
     * without an amount refunds everything). 500 / timeout → AMBIGUOUS: check the order before doing anything else.
     */
    public PaymentResult refund(String kashierOrderId, KashierAmount amount, String reason) {
        String op = "refund";
        requireNoTransaction(op);
        if (kashierOrderId == null || !SAFE_ID.matcher(kashierOrderId).matches()) {
            throw new IllegalArgumentException("kashierOrderId has an unexpected shape");
        }
        if (amount == null) throw new IllegalArgumentException("a refund always carries an amount");
        byte[] body = json(refundBody(amount, reason));
        HttpRequest req = HttpRequest.newBuilder(fepBase.resolve("/v3/orders/" + kashierOrderId))
                .timeout(config.readTimeout())
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header("Authorization", config.secretKey())
                .PUT(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        PaymentResult r = classify(send(op, req), REFUND_DONE);
        logOutcome(op, r.outcome().name(), r.httpStatus(), r.code());
        return r;
    }

    ObjectNode refundBody(KashierAmount amount, String reason) {
        ObjectNode b = mapper.createObjectNode();
        b.put("apiOperation", "REFUND");
        if (reason != null && !reason.isBlank()) b.put("reason", reason);
        b.putObject("transaction").put("amount", new java.math.BigDecimal(amount.toMajor()));
        return b;
    }

    // ── order lookup ─────────────────────────────────────────────────────────────

    /**
     * GET {api}/v3/payment/orders?search={ref} — Kashier's search is a partial, case-insensitive match, so the
     * results are filtered to {@code merchantOrderId} EXACTLY equal to {@code ref}. 0 → NOT_FOUND (AMBIGUOUS if
     * Kashier said there were more results than it returned), 1 → FOUND, more → AMBIGUOUS. HTTP failures throw
     * {@link KashierException}.
     */
    public OrderLookup getOrderByReference(String ref) {
        String op = "getOrderByReference";
        requireNoTransaction(op);
        requireText("ref", ref);
        URI uri = apiBase.resolve("/v3/payment/orders?search=" + KashierSignatures.rfc3986(ref)
                + "&limit=" + SEARCH_LIMIT);
        HttpRequest req = HttpRequest.newBuilder(uri)
                .timeout(config.readTimeout())
                .header("Accept", "application/json")
                .header("Authorization", config.secretKey())
                .GET()
                .build();
        Raw raw = send(op, req);
        JsonNode root = requireOk(op, raw);
        JsonNode data = root.path("data");
        if (!data.isArray()) {
            logOutcome(op, "AMBIGUOUS", raw.status, "no_data");
            throw new KashierException(op, KashierException.Kind.AMBIGUOUS, raw.status, "no_data");
        }
        List<JsonNode> exact = new ArrayList<>();
        for (JsonNode o : data) {
            if (ref.equals(text(o, "merchantOrderId"))) exact.add(o);
        }
        OrderLookup result;
        if (exact.size() > 1) {
            result = new OrderLookup(LookupOutcome.AMBIGUOUS, null);
        } else if (exact.size() == 1) {
            result = new OrderLookup(LookupOutcome.FOUND, orderInfo(exact.get(0)));
        } else {
            long total = root.path("pagination").path("total").asLong(data.size());
            result = new OrderLookup(total > data.size() ? LookupOutcome.AMBIGUOUS : LookupOutcome.NOT_FOUND, null);
        }
        logOutcome(op, result.outcome().name(), raw.status, null);
        return result;
    }

    private OrderInfo orderInfo(JsonNode o) {
        List<OrderTransaction> txs = new ArrayList<>();
        for (JsonNode t : o.path("transactions")) {
            txs.add(new OrderTransaction(safeCode(text(t, "operation")), safeCode(upper(text(t, "status"))),
                    safeCode(text(t, "transactionResponseCode")), safeId(text(t, "transactionId")),
                    amountOrNull(t.get("amount"))));
        }
        JsonNode order = o.path("order");
        return new OrderInfo(text(o, "merchantOrderId"),
                safeId(text(o, "orderId")),                       // NOT _id — a different (Mongo) id
                safeCode(upper(text(o, "status"))),
                amountOrNull(order.get("amount")),
                safeCode(text(order, "currency")),
                amountOrNull(o.get("totalCapturedAmount")),
                amountOrNull(o.get("totalRefundedAmount")),
                List.copyOf(txs));
    }

    // ── tokens ───────────────────────────────────────────────────────────────────

    /** DELETE {fep}/v3/cards/tokens/{token}?customerReference&merchantId — with the token hash and Authorization. */
    public DeleteResult deleteToken(String cardToken, String customerReference) {
        String op = "deleteToken";
        requireNoTransaction(op);
        requireText("cardToken", cardToken);
        requireText("customerReference", customerReference);
        URI uri = fepBase.resolve("/v3/cards/tokens/" + KashierSignatures.rfc3986(cardToken)
                + "?customerReference=" + KashierSignatures.rfc3986(customerReference)
                + "&merchantId=" + KashierSignatures.rfc3986(config.merchantId()));
        HttpRequest req = HttpRequest.newBuilder(uri)
                .timeout(config.readTimeout())
                .header("Accept", "application/json")
                .header("Authorization", config.secretKey())
                .header("Kashier-Hash", KashierSignatures.tokenHash(config.paymentApiKey(), config.merchantId(),
                        customerReference))
                .DELETE()
                .build();
        Raw raw = send(op, req);
        DeleteResult r;
        if (raw.kind == KashierException.Kind.NOT_SENT) {
            r = new DeleteResult(DeleteOutcome.NOT_SENT, 0, null);
        } else if (raw.kind == KashierException.Kind.AMBIGUOUS || raw.status >= 500 || raw.status == 408) {
            r = new DeleteResult(DeleteOutcome.AMBIGUOUS, raw.status, codeOf(readOrNull(raw.body)));
        } else if (raw.status >= 200 && raw.status < 300) {
            JsonNode b = readOrNull(raw.body);
            String status = b == null ? null : upper(text(b, "status"));
            r = new DeleteResult("FAILURE".equals(status) ? DeleteOutcome.REJECTED : DeleteOutcome.DELETED,
                    raw.status, codeOf(b));
        } else {
            r = new DeleteResult(DeleteOutcome.REJECTED, raw.status, codeOf(readOrNull(raw.body)));
        }
        logOutcome(op, r.outcome().name(), r.httpStatus(), r.code());
        return r;
    }

    // ── transport ────────────────────────────────────────────────────────────────

    /** One attempt. kind == null: an HTTP status arrived. */
    private record Raw(KashierException.Kind kind, int status, byte[] body) {}

    private Raw send(String op, HttpRequest req) {
        Raw raw;
        try {
            HttpResponse<byte[]> resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
            raw = new Raw(null, resp.statusCode(), resp.body() == null ? new byte[0] : resp.body());
        } catch (HttpConnectTimeoutException e) {
            raw = new Raw(KashierException.Kind.NOT_SENT, 0, new byte[0]);
        } catch (HttpTimeoutException e) {
            raw = new Raw(KashierException.Kind.AMBIGUOUS, 0, new byte[0]);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            raw = new Raw(KashierException.Kind.AMBIGUOUS, 0, new byte[0]);
        } catch (IOException | RuntimeException e) {
            raw = new Raw(neverConnected(e) ? KashierException.Kind.NOT_SENT : KashierException.Kind.AMBIGUOUS,
                    0, new byte[0]);
        }
        if (log.isDebugEnabled() && raw.kind == null) {
            log.debug("Kashier {} HTTP {} body {}", op, raw.status, KashierSanitizer.sanitizedText(raw.body));
        }
        return raw;
    }

    /** Connection refused / unknown host / no route — the request never left. */
    private static boolean neverConnected(Throwable e) {
        for (Throwable c = e; c != null; c = c.getCause()) {
            if (c instanceof ConnectException || c instanceof UnknownHostException
                    || c instanceof NoRouteToHostException || c instanceof UnresolvedAddressException) {
                return true;
            }
        }
        return false;
    }

    /** 2xx with a JSON body, else a {@link KashierException} (no body in its message). */
    private JsonNode requireOk(String op, Raw raw) {
        if (raw.kind != null) {
            logOutcome(op, raw.kind.name(), 0, null);
            throw new KashierException(op, raw.kind, 0, null);
        }
        JsonNode body = readOrNull(raw.body);
        if (raw.status >= 200 && raw.status < 300) {
            if (body == null) {
                logOutcome(op, "AMBIGUOUS", raw.status, "unreadable");
                throw new KashierException(op, KashierException.Kind.AMBIGUOUS, raw.status, "unreadable");
            }
            return body;
        }
        KashierException.Kind kind = raw.status >= 400 && raw.status < 500 && raw.status != 408
                ? KashierException.Kind.REJECTED : KashierException.Kind.AMBIGUOUS;
        String code = codeOf(body);
        logOutcome(op, kind.name(), raw.status, code);
        // 2026-12-05 (a createSession 403 whose reason was lost): Kashier's own words, allow-listed and scrubbed.
        log.warn("Kashier {} refused status={} reason={}", op, raw.status, refusalReason(raw.body, body));
        throw new KashierException(op, kind, raw.status, code);
    }

    private static final int REASON_MAX = 200;
    /** Card-token / key / agreement-like strings that might sit inside a message. */
    private static final Pattern SECRETISH = Pattern.compile(
            "(?i)\\b(ksk_[A-Za-z0-9_\\-]+|[A-Za-z0-9_\\-]{24,})\\b");

    /**
     * What a refused call's body says, for the log only — NEVER the body itself: only the allow-listed fields
     * ({@code status}, {@code message}, {@code code}, {@code error} (cause / message / code), {@code messages}) of the
     * {@link KashierSanitizer}-cleaned JSON, long / key-like words replaced, at most 200 characters. A non-JSON body →
     * its length only. Package-private for the test.
     */
    static String refusalReason(byte[] rawBody, JsonNode parsed) {
        if (parsed == null || !parsed.isObject()) {
            int n = rawBody == null ? 0 : rawBody.length;
            return n == 0 ? "empty body" : "non-JSON body, " + n + " bytes";
        }
        JsonNode b = KashierSanitizer.sanitize(parsed);
        List<String> parts = new java.util.ArrayList<>();
        for (String k : List.of("status", "message", "code", "errorCode")) {
            JsonNode v = b.get(k);
            if (v != null && v.isValueNode()) parts.add(k + "=" + v.asText());
        }
        JsonNode err = b.get("error");
        if (err != null && err.isValueNode()) parts.add("error=" + err.asText());
        if (err != null && err.isObject()) {
            for (String k : List.of("cause", "message", "code")) {
                JsonNode v = err.get(k);
                if (v != null && v.isValueNode()) parts.add("error." + k + "=" + v.asText());
            }
        }
        JsonNode msgs = b.get("messages");
        if (msgs != null) {
            if (msgs.isValueNode()) parts.add("messages=" + msgs.asText());
            else if (msgs.isArray() || msgs.isObject()) {
                List<String> ms = new java.util.ArrayList<>();
                msgs.elements().forEachRemaining(x -> {
                    if (x.isValueNode()) ms.add(x.asText());
                    else if (x.hasNonNull("message")) ms.add(x.get("message").asText());
                    else if (x.hasNonNull("en")) ms.add(x.get("en").asText());
                });
                if (!ms.isEmpty()) parts.add("messages=" + String.join(" | ", ms));
            }
        }
        if (parts.isEmpty()) {
            List<String> keys = new java.util.ArrayList<>();
            b.fieldNames().forEachRemaining(keys::add);
            return "no message; fields=" + String.join(",", keys.subList(0, Math.min(keys.size(), 15)));
        }
        String out = SECRETISH.matcher(String.join("; ", parts)).replaceAll("<redacted>")
                .replaceAll("[\\r\\n\\t]+", " ");
        return out.length() > REASON_MAX ? out.substring(0, REASON_MAX) : out;
    }

    /**
     * Pay / refund classification, on the shapes recorded in the 2026-11-30 spike:
     * success = 2xx, {@code response.result} SUCCESS (else the top-level {@code status}), {@code response.status} in
     * {@code done} (CAPTURED / REFUNDED) and {@code transactionResponseCode} 00. A 400 "Session already paid" (the
     * reference was ALREADY charged) is AMBIGUOUS, never DECLINED.
     */
    private PaymentResult classify(Raw raw, Set<String> done) {
        if (raw.kind != null) {
            return new PaymentResult(raw.kind == KashierException.Kind.NOT_SENT ? Outcome.NOT_SENT : Outcome.AMBIGUOUS,
                    0, null, null, null, null);
        }
        JsonNode body = readOrNull(raw.body);
        JsonNode resp = body != null && body.path("response").isObject() ? body.path("response") : null;
        String topStatus = body == null ? null : upper(text(body, "status"));
        String result = resp == null ? topStatus : upper(firstText(resp, "result"));
        if (result == null) result = topStatus;
        String opStatus = resp == null ? null : upper(text(resp, "status"));
        String code = codeOf(body);
        String orderId = resp == null ? null : safeId(text(resp, "orderId"));
        String txId = resp == null ? null : safeId(text(resp, "transactionId"));
        int http = raw.status;
        Outcome o;
        if (http >= 500 || http == 408) {
            o = Outcome.AMBIGUOUS;
        } else if (body == null) {
            o = http >= 400 ? Outcome.DECLINED : Outcome.AMBIGUOUS;   // an unreadable 2xx may have charged
        } else if ("already_paid".equals(code)
                || (opStatus != null && AMBIGUOUS_STATUSES.contains(opStatus))
                || (result != null && AMBIGUOUS_STATUSES.contains(result))
                || (code != null && AMBIGUOUS_CODES.contains(code.toLowerCase(Locale.ROOT)))) {
            o = Outcome.AMBIGUOUS;
        } else if (http >= 200 && http < 300 && "SUCCESS".equals(result) && opStatus != null && done.contains(opStatus)
                && "00".equals(code)) {
            o = Outcome.SUCCEEDED;
        } else if ("FAILURE".equals(result) || "FAILURE".equals(opStatus) || "FAILED".equals(opStatus)
                || (http >= 400 && http < 500)) {
            o = Outcome.DECLINED;
        } else {
            o = Outcome.AMBIGUOUS;
        }
        return new PaymentResult(o, http, safeCode(opStatus != null ? opStatus : result), code, orderId, txId);
    }

    // ── helpers ──────────────────────────────────────────────────────────────────

    private static void requireNoTransaction(String op) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Kashier " + op + " must be called with no DB transaction open");
        }
    }

    private static void requireText(String name, String v) {
        if (v == null || v.isBlank()) throw new IllegalArgumentException(name + " is required");
    }

    private byte[] json(JsonNode n) {
        try {
            return mapper.writeValueAsBytes(n);
        } catch (Exception e) {
            throw new IllegalStateException("Kashier request body could not be written");
        }
    }

    private JsonNode readOrNull(byte[] raw) {
        if (raw == null || raw.length == 0) return null;
        try {
            JsonNode n = mapper.readTree(raw);
            return n == null || n.isMissingNode() || !n.isContainerNode() ? null : n;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Kashier's code: {@code response.transactionResponseCode} (or a top-level one), else a fixed slug for the
     * {@code error.cause} texts the spike recorded, else "other" when there is a cause / message. Never free text.
     */
    static String codeOf(JsonNode body) {
        if (body == null) return null;
        String c = firstText(body.path("response"), "transactionResponseCode");
        if (c == null) c = firstText(body, "transactionResponseCode", "code", "errorCode");
        if (c != null) return safeCode(c);
        String cause = text(body.path("error"), "cause");
        if (cause == null) cause = text(body, "message");
        if (cause == null) return null;
        String k = cause.trim().toLowerCase(Locale.ROOT);
        if (k.equals("session already paid")) return "already_paid";
        if (k.equals("invalid card details") || k.equals("card details is invalid")) return "invalid_card";
        if (k.startsWith("something went wrong")) return "server_error";
        if (k.startsWith("order amount must be greater")) return "amount_too_small";
        if (k.contains("minimum days between payments")) return "agreement_incomplete";
        if (k.equals("not authorized to perform this action")) return "not_authorized";
        if (k.equals("\"customer\" is required")) return "customer_required";
        if (k.equals("token deleted successfully.") || k.equals("success")) return null;
        return "other";
    }

    private static String text(JsonNode n, String field) {
        if (n == null) return null;
        JsonNode v = n.get(field);
        return v == null || v.isNull() || v.isContainerNode() ? null : v.asText();
    }

    private static String firstText(JsonNode n, String... fields) {
        for (String f : fields) {
            String v = text(n, f);
            if (v != null && !v.isBlank()) return v;
        }
        return null;
    }

    private static String upper(String s) {
        return s == null ? null : s.trim().toUpperCase(Locale.ROOT);
    }

    private static String safeCode(String s) {
        if (s == null) return null;
        return SAFE_CODE.matcher(s).matches() ? s : "other";
    }

    private static String safeId(String s) {
        return s != null && SAFE_ID.matcher(s).matches() ? s : null;
    }

    private static Long amountOrNull(JsonNode v) {
        if (v == null || v.isNull() || v.isContainerNode()) return null;
        try {
            return KashierAmount.parseMajor(v.isNumber() ? v.decimalValue().toPlainString() : v.asText());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static URI kashierHttpsUrl(String url) {
        if (url == null) return null;
        try {
            URI u = URI.create(url);
            String host = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.ROOT);
            boolean kashier = host.equals("kashier.io") || host.endsWith(".kashier.io");
            return "https".equalsIgnoreCase(u.getScheme()) && kashier ? u : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static void logOutcome(String op, String outcome, int status, String code) {
        log.info("Kashier {} outcome={} status={}{}", op, outcome, status == 0 ? "none" : status,
                code == null ? "" : " code=" + code);
    }
}
