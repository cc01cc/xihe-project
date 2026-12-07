package com.cc01cc.p.xihe.cp.runtime;

import java.time.Duration;
import java.util.Optional;

/** Stable failure codes for a resumable download. */
public class ResumableDownloadException extends RuntimeException {

    /** How the caller should react to this failure without inspecting the message. */
    public enum FailureKind {
        /** Retrying the same request can resume from the retained partial. */
        RETRYABLE,
        /** The partial is unusable; retrying must start from byte zero. */
        RESTART_REQUIRED,
        /** Retrying cannot succeed until the input changes. */
        PERMANENT
    }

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

    public FailureKind failureKind() {
        if (retryable && !discardPartial) {
            return FailureKind.RETRYABLE;
        }
        if (discardPartial) {
            return FailureKind.RESTART_REQUIRED;
        }
        return FailureKind.PERMANENT;
    }

    Optional<Duration> retryAfter() {
        return Optional.ofNullable(retryAfter);
    }
}
