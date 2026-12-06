package com.cc01cc.p.xihe.cp.proxy;

/**
 * One frozen proxy choice: {@code direct} or {@code proxy:<key>}.
 *
 * <p>The wire form is the only form persisted (registry, workspace, session and Run rows all use
 * it). Parsing is strict because a typo must not degrade into "direct": an unknown shape is a
 * rejected request, not a silent fallback to no proxy (D-2004 §2 "越界必须拒绝").</p>
 */
public record ProxySelection(boolean direct, String proxyKey) {

    public static final String DIRECT = "direct";
    private static final String PREFIX = "proxy:";
    private static final int MAX_KEY_LENGTH = 64;

    public ProxySelection {
        if (direct && proxyKey != null) {
            throw new IllegalArgumentException("direct selection cannot carry a proxy key");
        }
        if (!direct && (proxyKey == null || proxyKey.isBlank())) {
            throw new IllegalArgumentException("proxy selection requires a proxy key");
        }
    }

    public static ProxySelection directValue() {
        return new ProxySelection(true, null);
    }

    public static ProxySelection of(String proxyKey) {
        return new ProxySelection(false, validateKey(proxyKey));
    }

    /** Parses the persisted wire form. Blank is rejected; {@code direct} is the only bare literal. */
    public static ProxySelection parse(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("proxy selection is required");
        }
        String value = raw.trim();
        if (DIRECT.equals(value)) {
            return directValue();
        }
        if (!value.startsWith(PREFIX)) {
            throw new IllegalArgumentException(
                    "proxy selection must be 'direct' or 'proxy:<key>': " + raw);
        }
        return of(value.substring(PREFIX.length()));
    }

    /** The persisted / API spelling. */
    public String wireValue() {
        return direct ? DIRECT : PREFIX + proxyKey;
    }

    /** The registry key a non-direct selection points at; {@code null} for direct. */
    public String referencedKey() {
        return proxyKey;
    }

    private static String validateKey(String proxyKey) {
        String key = proxyKey == null ? null : proxyKey.trim();
        if (key == null || key.isEmpty() || key.length() > MAX_KEY_LENGTH) {
            throw new IllegalArgumentException("proxy key must be 1..64 characters");
        }
        for (int index = 0; index < key.length(); index++) {
            char ch = key.charAt(index);
            boolean allowed = (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z')
                    || (ch >= '0' && ch <= '9') || ch == '.' || ch == '_' || ch == '-';
            if (!allowed) {
                throw new IllegalArgumentException("proxy key contains an illegal character: " + proxyKey);
            }
        }
        char first = key.charAt(0);
        if (first == '.' || first == '_' || first == '-') {
            throw new IllegalArgumentException("proxy key must start with a letter or digit");
        }
        return key;
    }
}
