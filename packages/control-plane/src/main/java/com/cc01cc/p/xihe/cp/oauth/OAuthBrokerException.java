package com.cc01cc.p.xihe.cp.oauth;

public class OAuthBrokerException extends RuntimeException {
    public enum Kind {
        REAUTH_REQUIRED,
        TOKEN_UNAVAILABLE
    }
    private final Kind kind;
    public OAuthBrokerException(Kind kind, String message) {
        super(message);
        this.kind = kind;
    }
    public OAuthBrokerException(Kind kind, String message, Throwable cause) {
        super(message, cause);
        this.kind = kind;
    }
    public Kind kind() {
        return kind;
    }
}
