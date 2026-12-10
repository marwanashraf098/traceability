package com.traceability;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.http.HttpStatus;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Prod 2026-12-09: "Unexpected database error: Incorrect result size: expected 1, actual 0" with no stack trace —
 * nothing said which query found no row. An unexpected DataAccessException is now logged with its stack trace.
 * Revert check: the exception argument removed from the log call → d1 red.
 */
@ExtendWith(OutputCaptureExtension.class)
class ApiExceptionHandlerDataAccessLogTest {

    @Test
    void d1_unexpectedDataAccess_logsTheStackTrace_bodyUnchanged(CapturedOutput out) {
        var res = new ApiExceptionHandler().handleDataAccess(thrownHere());
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(res.getBody().error()).isEqualTo("DATABASE_ERROR");
        assertThat(out.getAll())
            .contains("Unexpected database error: Incorrect result size: expected 1, actual 0")
            .contains("org.springframework.dao.EmptyResultDataAccessException")
            .contains("at com.traceability.ApiExceptionHandlerDataAccessLogTest.thrownHere");
    }

    static EmptyResultDataAccessException thrownHere() {
        try {
            throw new EmptyResultDataAccessException(1);
        } catch (EmptyResultDataAccessException e) {
            return e;
        }
    }
}
