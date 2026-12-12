package com.cc01cc.p.xihe.cp.llm;

import org.springframework.http.HttpStatus;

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
