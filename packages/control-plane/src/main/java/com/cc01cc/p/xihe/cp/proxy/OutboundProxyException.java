package com.cc01cc.p.xihe.cp.proxy;

import java.io.IOException;

/** A proxy configuration or resolution failure with a stable, user-readable code. */
public final class OutboundProxyException extends IOException {

    public static final String MODE_INVALID = "OUTBOUND_PROXY_MODE_INVALID";
    public static final String URL_INVALID = "OUTBOUND_PROXY_URL_INVALID";
    public static final String SCHEME_UNSUPPORTED = "OUTBOUND_PROXY_SCHEME_UNSUPPORTED";
    public static final String AUTH_UNSUPPORTED = "OUTBOUND_PROXY_AUTH_UNSUPPORTED";

    private final String code;

    private OutboundProxyException(String code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    public String code() {
        return code;
    }

    public static OutboundProxyException modeInvalid(String detail, Throwable cause) {
        return new OutboundProxyException(MODE_INVALID, detail, cause);
    }

    public static OutboundProxyException urlInvalid(String detail, Throwable cause) {
        return new OutboundProxyException(URL_INVALID, detail, cause);
    }

    public static OutboundProxyException schemeUnsupported(String detail) {
        return new OutboundProxyException(SCHEME_UNSUPPORTED, detail, null);
    }

    public static OutboundProxyException authUnsupported(String detail) {
        return new OutboundProxyException(AUTH_UNSUPPORTED, detail, null);
    }
}
