package com.cc01cc.p.xihe.cp.harness;

/** Fail-closed replay error with a stable code. */
public class HarnessReplayException extends RuntimeException {

    private final String code;

    public HarnessReplayException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
