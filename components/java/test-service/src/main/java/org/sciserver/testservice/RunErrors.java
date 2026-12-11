package org.sciserver.testservice;

import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

/** Return deliberate safe reasons for run failures, never causes, upstream bodies or stack traces. */
@RestControllerAdvice(assignableTypes = {TestHarness.class, AccountBrokerController.class, ToyCompute.class})
public class RunErrors {
    /** Expose only the deliberate reason and status, without caching session-specific diagnostics. */
    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, Object>> status(ResponseStatusException exception) {
        String reason = exception.getReason();
        return ResponseEntity.status(exception.getStatus()).header("Cache-Control", "no-store")
                .body(Map.of("status", exception.getRawStatusCode(),
                        "message", reason == null ? "Test-service request failed" : reason));
    }
}
