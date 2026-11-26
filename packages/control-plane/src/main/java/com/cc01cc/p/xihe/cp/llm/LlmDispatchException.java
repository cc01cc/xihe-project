package com.cc01cc.p.xihe.cp.llm;

import org.springframework.http.HttpStatus;

/**
 * Fail-closed dispatch rejection carrying a machine code for the problem+json response (task-1201).
 * Codes are stable and never embed the provider key or any header value.
 */
public class LlmDispatchException extends RuntimeException {

    private final HttpStatus status;
    private final String code;

    public LlmDispatchException(HttpStatus status, String code, String detail) {
        super(detail);
        this.status = status;
        this.code = code;
    }

    public HttpStatus status() {
        return status;
    }

    public String code() {
        return code;
    }
}
