package com.cc01cc.p.xihe.cp.proxy;

import java.util.Locale;
import java.util.Map;

public enum OutboundProxyMode {
    SYSTEM("system"),
    DIRECT("direct");
    public static final String ENV_KEY = "XIHE_OUTBOUND_PROXY_MODE";
    private final String wireName;
    OutboundProxyMode(String wireName) {
        this.wireName = wireName;
    }
    public String wireName() {
        return wireName;
    }
    public static OutboundProxyMode parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return SYSTEM;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (OutboundProxyMode mode : values()) {
            if (mode.wireName.equals(normalized)) {
                return mode;
            }
        }
        throw new IllegalArgumentException(
                "outbound proxy mode must be 'system' or 'direct': " + raw);
    }
    public static OutboundProxyMode fromEnvironment(Map<String, String> environment) {
        String raw = environment == null ? null : environment.get(ENV_KEY);
        return parse(raw);
    }
}
