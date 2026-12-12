package com.traceability.onboarding;

import com.traceability.identity.AuthController;
import com.traceability.identity.model.SignupRequest;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Shopify 2.2.2 — the signed-out half of {app}/connect/shopify#link=&lt;nonce&gt;, for a merchant who
 * installed from the App Store with no Traced account (the non-embedded install parked the token
 * under a pending link). Public (SecurityConfig); the nonce is the only key and travels in the
 * request BODY, never a path or query. The shop is never an input — it comes from the link.
 *
 * <ul>
 *   <li>{@code POST /public/preview {link}} → the link's shop (410 PENDING_LINK_INVALID otherwise).
 *       Never consumes.</li>
 *   <li>{@code POST /public/signup {link, …signup form}} → creates the account with the store linked
 *       and signs the owner in like /auth/signup (refresh cookie + access token).</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/shopify/pending-link/public")
public class PendingLinkPublicController {

    private final PendingLinkStore store;
    private final EmbeddedOnboardingService service;

    public PendingLinkPublicController(PendingLinkStore store, EmbeddedOnboardingService service) {
        this.store   = store;
        this.service = service;
    }

    public record LinkBody(String link) {}

    public record PublicPreview(String shopDomain) {}

    /** The signup form plus the pending link. */
    public record LinkSignupBody(String link, String tenantName, String name, String email, String phone,
                                 String password, boolean consent,
                                 com.fasterxml.jackson.databind.JsonNode intent) {
        @Override public String toString() { return "LinkSignupBody[redacted]"; }
    }

    public record LinkSignupResponse(String accessToken, String shopDomain) {
        @Override public String toString() { return "LinkSignupResponse[shop=" + shopDomain + "]"; }
    }

    @PostMapping("/preview")
    public PublicPreview preview(@RequestBody LinkBody body) {
        return new PublicPreview(store.peekShop(body == null ? null : body.link()));
    }

    @PostMapping("/signup")
    public LinkSignupResponse signup(@RequestBody LinkSignupBody body, HttpServletRequest request,
                                     HttpServletResponse response) {
        if (body == null) throw PendingLinkStore.invalid();
        SignupRequest form = new SignupRequest(body.tenantName(), body.name(), body.email(), body.phone(),
                body.password(), body.consent(), null, body.intent());
        EmbeddedOnboardingService.LinkedSignup done = service.signupWithPendingLink(
                body.link(), form, request.getRemoteAddr(), request.getHeader(HttpHeaders.USER_AGENT));
        AuthController.setRefreshCookie(response, done.session().refreshToken(), AuthController.COOKIE_MAX_AGE);
        return new LinkSignupResponse(done.session().accessToken(), done.shopDomain());
    }
}
