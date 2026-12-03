package com.traceability.admin;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.yubico.webauthn.AssertionRequest;
import com.yubico.webauthn.AssertionResult;
import com.yubico.webauthn.FinishAssertionOptions;
import com.yubico.webauthn.FinishRegistrationOptions;
import com.yubico.webauthn.RegistrationResult;
import com.yubico.webauthn.RelyingParty;
import com.yubico.webauthn.StartAssertionOptions;
import com.yubico.webauthn.StartRegistrationOptions;
import com.yubico.webauthn.data.AuthenticatorSelectionCriteria;
import com.yubico.webauthn.data.ByteArray;
import com.yubico.webauthn.data.PublicKeyCredential;
import com.yubico.webauthn.data.PublicKeyCredentialCreationOptions;
import com.yubico.webauthn.data.RelyingPartyIdentity;
import com.yubico.webauthn.data.ResidentKeyRequirement;
import com.yubico.webauthn.data.UserIdentity;
import com.yubico.webauthn.data.UserVerificationRequirement;
import com.yubico.webauthn.exception.AssertionFailedException;
import com.yubico.webauthn.exception.RegistrationFailedException;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.Set;

/**
 * The admin panel's WebAuthn relying party (Yubico java-webauthn-server). RP id = {@code ADMIN_WEBAUTHN_RP_ID}, the
 * only accepted origin = {@code ADMIN_WEBAUTHN_ORIGIN}. User verification is REQUIRED for every ceremony (a PIN or
 * biometric on the authenticator, not just a touch). No TOTP, no fallback.
 */
@Component
public class AdminWebAuthn {

    public static final String REGISTRATION = "registration";
    public static final String ASSERTION = "assertion";

    private final RelyingParty rp;

    public AdminWebAuthn(AdminDb db) {
        AdminSettings s = db.settings();
        this.rp = !db.available() ? null : RelyingParty.builder()
                .identity(RelyingPartyIdentity.builder().id(s.rpId()).name("Traced admin").build())
                .credentialRepository(new AdminCredentialRepository(db))
                .origins(Set.of(s.origin()))
                .allowUntrustedAttestation(true)   // attestation "none": we trust the founder, not the vendor
                .build();
    }

    /** Returns the stored request JSON; the browser gets {@link #creationJson(String)}. */
    public String startRegistration(String email, byte[] userHandle) {
        PublicKeyCredentialCreationOptions req = rp.startRegistration(StartRegistrationOptions.builder()
                .user(UserIdentity.builder().name(email).displayName(email).id(new ByteArray(userHandle)).build())
                .authenticatorSelection(AuthenticatorSelectionCriteria.builder()
                        .residentKey(ResidentKeyRequirement.PREFERRED)
                        .userVerification(UserVerificationRequirement.REQUIRED)
                        .build())
                .timeout(120_000L)
                .build());
        try {
            return req.toJson();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    public String creationJson(String storedRequest) {
        try {
            return PublicKeyCredentialCreationOptions.fromJson(storedRequest).toCredentialsCreateJson();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** @throws CeremonyFailed for anything that isn't a valid, user-verified registration of this request */
    public RegistrationResult finishRegistration(String storedRequest, String responseJson) {
        try {
            RegistrationResult r = rp.finishRegistration(FinishRegistrationOptions.builder()
                    .request(PublicKeyCredentialCreationOptions.fromJson(storedRequest))
                    .response(PublicKeyCredential.parseRegistrationResponseJson(responseJson))
                    .build());
            if (!r.isUserVerified()) throw new CeremonyFailed("user not verified");
            return r;
        } catch (RegistrationFailedException | IOException | RuntimeException e) {
            if (e instanceof CeremonyFailed cf) throw cf;
            throw new CeremonyFailed(e.getClass().getSimpleName());
        }
    }

    public String startAssertion(String email) {
        AssertionRequest req = rp.startAssertion(StartAssertionOptions.builder()
                .username(email)
                .userVerification(UserVerificationRequirement.REQUIRED)
                .timeout(120_000L)
                .build());
        try {
            return req.toJson();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    public String requestJson(String storedRequest) {
        try {
            return AssertionRequest.fromJson(storedRequest).toCredentialsGetJson();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** @throws CeremonyFailed for anything that isn't a valid, user-verified assertion of this request */
    public AssertionResult finishAssertion(String storedRequest, String responseJson) {
        try {
            AssertionResult r = rp.finishAssertion(FinishAssertionOptions.builder()
                    .request(AssertionRequest.fromJson(storedRequest))
                    .response(PublicKeyCredential.parseAssertionResponseJson(responseJson))
                    .build());
            if (!r.isSuccess() || !r.isUserVerified()) throw new CeremonyFailed("assertion not verified");
            return r;
        } catch (AssertionFailedException | IOException | RuntimeException e) {
            if (e instanceof CeremonyFailed cf) throw cf;
            throw new CeremonyFailed(e.getClass().getSimpleName());
        }
    }

    /** A failed ceremony; the message is a class name / fixed text only (never client data). */
    public static class CeremonyFailed extends RuntimeException {
        public CeremonyFailed(String reason) {
            super(reason);
        }
    }
}
