package com.cc01cc.p.xihe.cp.proxy;

import java.util.Locale;

/**
 * D-2004 §1: the first three product egresses that share one proxy registry but keep their own
 * selection rows.
 *
 * <p>{@code web_fetch} stays direct-by-design and is deliberately absent here. A single generic
 * proxy form that claims to cover every egress is exactly the shape this enum prevents: a new
 * egress needs its own constant, its own policy row and its own acceptance tests.</p>
 */
public enum ProxyExitKind {

    PROVIDER_CONNECTION("provider_connection"),
    REMOTE_MCP("remote_mcp"),
    NODE_DOWNLOAD("node_download");

    private final String wireName;

    ProxyExitKind(String wireName) {
        this.wireName = wireName;
    }

    /** The persisted / API spelling. Stable: the migration CHECK lists the same three values. */
    public String wireName() {
        return wireName;
    }

    /** Strict parser for API input; an unknown value is rejected instead of silently ignored. */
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
