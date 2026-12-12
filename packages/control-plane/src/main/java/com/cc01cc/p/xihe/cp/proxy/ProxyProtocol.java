package com.cc01cc.p.xihe.cp.proxy;

import java.util.Locale;

public enum ProxyProtocol {
    HTTP("http"),
    HTTPS("https"),
    CONNECT("connect"),
    SOCKS5("socks5");
    private final String wireName;
    ProxyProtocol(String wireName) {
        this.wireName = wireName;
    }
    public String wireName() {
        return wireName;
    }
    public static ProxyProtocol parse(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("proxy protocol is required");
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if ("socks5h".equals(normalized)) {
            throw new IllegalArgumentException(
                    "socks5h is not supported: proxy-side DNS would bypass local IP pinning");
        }
        for (ProxyProtocol protocol : values()) {
            if (protocol.wireName.equals(normalized)) {
                return protocol;
            }
        }
        throw new IllegalArgumentException("unknown proxy protocol: " + raw);
    }
    public boolean supportsTunnel() {
        return this == HTTPS || this == CONNECT || this == SOCKS5;
    }
}
