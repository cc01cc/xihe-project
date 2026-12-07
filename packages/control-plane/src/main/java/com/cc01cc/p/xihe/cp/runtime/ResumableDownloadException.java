package com.cc01cc.p.xihe.cp.runtime;

import java.time.Duration;
import java.util.Optional;

/** Stable failure codes for a resumable download. */
public class ResumableDownloadException extends RuntimeException {

    private final String code;
    private final boolean retryable;
    private final boolean discardPartial;
    private final Duration retryAfter;

    public ResumableDownloadException(
            String code,
            String message,
            boolean retryable,
            boolean discardPartial) {
        this(code, message, retryable, discardPartial, null, Optional.empty());
    }

    ResumableDownloadException(
            String code,
            String message,
            boolean retryable,
            boolean discardPartial,
            Throwable cause) {
        this(code, message, retryable, discardPartial, cause, Optional.empty());
    }

    ResumableDownloadException(
            String code,
            String message,
            boolean retryable,
            boolean discardPartial,
            Throwable cause,
            Optional<Duration> retryAfter) {
        super(message, cause);
        this.code = code;
        this.retryable = retryable;
        this.discardPartial = discardPartial;
        this.retryAfter = retryAfter.orElse(null);
    }

    public String code() {
        return code;
    }

    public boolean retryable() {
        return retryable;
    }

    public boolean discardPartial() {
        return discardPartial;
    }

    Optional<Duration> retryAfter() {
        return Optional.ofNullable(retryAfter);
    }
}
