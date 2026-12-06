package com.cc01cc.p.xihe.cp.proxy;

import java.util.Locale;

/**
 * D-2004 §2/§3: the transport a registry entry speaks.
 *
 * <p>{@code socks5} is the only SOCKS variant admitted. {@code socks5h} is rejected on purpose:
 * it delegates DNS resolution to the proxy, which would bypass the local resolve-then-validate
 * pinning that Provider egress keeps (D-2004 §3). Adding a variant later requires a new constant
 * plus the pinning review that goes with it.</p>
 */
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

    /** Whether the proxy can carry a CONNECT tunnel. Plain {@code http} proxies are not assumed to. */
    public boolean supportsTunnel() {
        return this == HTTPS || this == CONNECT || this == SOCKS5;
    }
}
