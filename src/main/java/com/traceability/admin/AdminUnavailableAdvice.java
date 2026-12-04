package com.traceability.admin;

import com.zaxxer.hikari.pool.HikariPool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Admin API controllers only, ahead of ApiExceptionHandler: when the admin pool can't connect — right after the
 * deploy, before ops gave {@code traced_admin} LOGIN (V267 leaves it NOLOGIN), or the database is down — the answer is
 * a clean 503 {@code ADMIN_UNAVAILABLE}, not ApiExceptionHandler's 500 DATABASE_ERROR. The session filter does the same
 * for the cookie lookup ({@link AdminSessionFilter}). Merchant controllers are untouched (assignableTypes).
 */
@RestControllerAdvice(assignableTypes = {AdminAuthController.class, AdminSecurityController.class,
        com.traceability.admin.search.AdminSearchController.class})
@Order(Ordered.HIGHEST_PRECEDENCE)
public class AdminUnavailableAdvice {

    private static final Logger log = LoggerFactory.getLogger(AdminUnavailableAdvice.class);

    @ExceptionHandler({CannotGetJdbcConnectionException.class, CannotCreateTransactionException.class,
            HikariPool.PoolInitializationException.class})
    ResponseEntity<Map<String, String>> unavailable(RuntimeException e) {
        log.warn("admin db unreachable: {}", e.getClass().getSimpleName());
        Map<String, String> body = new LinkedHashMap<>();
        body.put("code", "ADMIN_UNAVAILABLE");
        body.put("message_en", AdminException.UNAVAILABLE);
        body.put("message_ar", AdminException.UNAVAILABLE);
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).contentType(MediaType.APPLICATION_JSON).body(body);
    }
}
