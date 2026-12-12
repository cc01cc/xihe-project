package com.cc01cc.p.xihe.cp.proxy;

public record ProxySelection(Mode mode, String proxyKey) {
    public enum Mode {
        SYSTEM,
        DIRECT,
        REGISTRY
    }
    public static final String SYSTEM = "system";
    public static final String DIRECT = "direct";
    private static final String PREFIX = "proxy:";
    private static final int MAX_KEY_LENGTH = 64;
    public ProxySelection {
        if (mode == null) {
            throw new IllegalArgumentException("proxy selection mode is required");
        }
        if (mode != Mode.REGISTRY && proxyKey != null) {
            throw new IllegalArgumentException("only a registry selection carries a proxy key");
        }
        if (mode == Mode.REGISTRY && (proxyKey == null || proxyKey.isBlank())) {
            throw new IllegalArgumentException("proxy selection requires a proxy key");
        }
    }
    public static ProxySelection systemValue() {
        return new ProxySelection(Mode.SYSTEM, null);
    }
    public static ProxySelection directValue() {
        return new ProxySelection(Mode.DIRECT, null);
    }
    public static ProxySelection of(String proxyKey) {
        return new ProxySelection(Mode.REGISTRY, validateKey(proxyKey));
    }
    public static ProxySelection parse(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("proxy selection is required");
        }
        String value = raw.trim();
        if (SYSTEM.equals(value)) {
            return systemValue();
        }
        if (DIRECT.equals(value)) {
            return directValue();
        }
        if (!value.startsWith(PREFIX)) {
            throw new IllegalArgumentException(
                    "proxy selection must be 'system', 'direct' or 'proxy:<key>': " + raw);
        }
        return of(value.substring(PREFIX.length()));
    }
    public String wireValue() {
        return switch (mode) {
            case SYSTEM -> SYSTEM;
            case DIRECT -> DIRECT;
            case REGISTRY -> PREFIX + proxyKey;
        };
    }
    public boolean system() {
        return mode == Mode.SYSTEM;
    }
    public boolean direct() {
        return mode == Mode.DIRECT;
    }
    public boolean registry() {
        return mode == Mode.REGISTRY;
    }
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
