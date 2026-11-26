package com.cc01cc.p.xihe.cp.llm;

import java.io.IOException;

/**
 * Signal that one attempt is retryable under the three-condition gate (task-1233).
 *
 * <p>Deliberately not an {@link IOException}: only exceptions of this exact type are retried
 * (see the {@code RetryConfig.retryOnException} predicate), so a mid-stream {@code IOException}
 * can never be replayed after the first byte has reached the client.</p>
 */
final class RetryableAttemptException extends RuntimeException { // OK: exception type, not a Spring bean

    private final transient int httpStatus;
    private final transient byte[] errorBody;
    private final transient Long retryAfterMs;
    private final transient long elapsedMs;
    private final transient IOException transportCause;

    RetryableAttemptException(int httpStatus, byte[] errorBody, Long retryAfterMs,
                              long elapsedMs, String message) {
        this(httpStatus, errorBody, retryAfterMs, elapsedMs, message, null);
    }

    RetryableAttemptException(int httpStatus, byte[] errorBody, Long retryAfterMs,
                              long elapsedMs, String message, IOException transportCause) {
        super(message, null, false, false);
        this.httpStatus = httpStatus;
        this.errorBody = errorBody == null ? new byte[0] : errorBody;
        this.retryAfterMs = retryAfterMs;
        this.elapsedMs = elapsedMs;
        this.transportCause = transportCause;
    }

    int httpStatus() {
        return httpStatus;
    }

    byte[] errorBody() {
        return errorBody;
    }

    Long retryAfterMs() {
        return retryAfterMs;
    }

    long elapsed() {
        return elapsedMs;
    }

    IOException transportCause() {
        return transportCause;
    }
}
