package com.cc01cc.p.xihe.cp.proxy;

import java.util.Locale;

public enum ProxyExitKind {
    PROVIDER_CONNECTION("provider_connection"),
    REMOTE_MCP("remote_mcp"),
    NODE_DOWNLOAD("node_download");
    private final String wireName;
    ProxyExitKind(String wireName) {
        this.wireName = wireName;
    }
    public String wireName() {
        return wireName;
    }
    public static ProxyExitKind parse(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("exit kind is required");
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (ProxyExitKind kind : values()) {
            if (kind.wireName.equals(normalized)) {
                return kind;
            }
        }
        throw new IllegalArgumentException("unknown exit kind: " + raw);
    }
}
