package com.cc01cc.p.xihe.cp.egress;

import java.io.IOException;

/** Stable provider-proxy failure codes. The exception never carries credential values. */
public final class ProviderProxyException extends IOException {

    public static final String PROVIDER_PROXY_NOT_ALLOWED = "PROVIDER_PROXY_NOT_ALLOWED";
    public static final String PROVIDER_PROXY_PROTOCOL_UNSUPPORTED =
            "PROVIDER_PROXY_PROTOCOL_UNSUPPORTED";
    public static final String PROVIDER_PROXY_AUTH_FAILED = "PROVIDER_PROXY_AUTH_FAILED";
    public static final String PROVIDER_PROXY_CONNECT_FAILED = "PROVIDER_PROXY_CONNECT_FAILED";

    private final String errorCode;

    private ProviderProxyException(String errorCode, String detail, Throwable cause) {
        super(detail, cause);
        this.errorCode = errorCode;
    }

    public String errorCode() {
        return errorCode;
    }

    static ProviderProxyException notAllowed(String detail) {
        return new ProviderProxyException(PROVIDER_PROXY_NOT_ALLOWED, detail, null);
    }

    static ProviderProxyException notAllowed(String detail, Throwable cause) {
        return new ProviderProxyException(PROVIDER_PROXY_NOT_ALLOWED, detail, cause);
    }

    static ProviderProxyException protocolUnsupported(String detail) {
        return new ProviderProxyException(PROVIDER_PROXY_PROTOCOL_UNSUPPORTED, detail, null);
    }

    static ProviderProxyException auth(String detail) {
        return new ProviderProxyException(PROVIDER_PROXY_AUTH_FAILED, detail, null);
    }

    static ProviderProxyException connect(String detail, IOException cause) {
        return new ProviderProxyException(PROVIDER_PROXY_CONNECT_FAILED, detail, cause);
    }
}
