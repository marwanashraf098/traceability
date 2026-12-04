package com.traceability.admin;

import com.traceability.ApiException;
import org.springframework.http.HttpStatus;

/** Admin panel errors — {code, message_en, message_ar} through ApiExceptionHandler (the panel is English-only). */
public class AdminException extends ApiException {

    public static final String SIGN_IN_FAILED = "Sign-in failed. Check your details and try again.";

    public AdminException(HttpStatus status, String code, String message) {
        super(code, message, message, status);
    }

    public static AdminException signInFailed() {
        return new AdminException(HttpStatus.UNAUTHORIZED, "SIGN_IN_FAILED", SIGN_IN_FAILED);
    }

    public static AdminException tooManyAttempts() {
        return new AdminException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_ATTEMPTS",
                "Too many attempts. Try again in 15 minutes.");
    }

    public static final String UNAVAILABLE = "The admin panel can't reach its database right now. Try again in a minute.";

    /** 503: the admin pool can't connect (e.g. right after the deploy, before ops gave traced_admin LOGIN). */
    public static AdminException unavailable() {
        return new AdminException(HttpStatus.SERVICE_UNAVAILABLE, "ADMIN_UNAVAILABLE", UNAVAILABLE);
    }

    public static AdminException notFound() {
        return new AdminException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Not found.");
    }

    public static AdminException stepUpRequired() {
        return new AdminException(HttpStatus.FORBIDDEN, "STEP_UP_REQUIRED",
                "Confirm with your passkey first.");
    }

    public static AdminException badRequest(String code, String message) {
        return new AdminException(HttpStatus.BAD_REQUEST, code, message);
    }

    public static AdminException conflict(String code, String message) {
        return new AdminException(HttpStatus.CONFLICT, code, message);
    }
}
