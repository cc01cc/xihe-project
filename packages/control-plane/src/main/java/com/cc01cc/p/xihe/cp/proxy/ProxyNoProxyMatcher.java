package com.cc01cc.p.xihe.cp.proxy;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

public final class ProxyNoProxyMatcher {
    private static final Pattern IPV4_LITERAL =
            Pattern.compile("^[0-9]{1,3}(\\.[0-9]{1,3}){3}$");
    private ProxyNoProxyMatcher() {}
    public static boolean matches(List<String> noProxyEntries, String targetHost) {
        if (noProxyEntries == null || noProxyEntries.isEmpty()) {
            return false;
        }
        String host = normalizeHost(targetHost);
        if (host == null) {
            return false;
        }
        for (String raw : noProxyEntries) {
            if (raw == null) {
                continue;
            }
            String entry = raw.trim().toLowerCase(Locale.ROOT);
            if (entry.isEmpty()) {
                continue;
            }
            if ("*".equals(entry)) {
                return true;
            }
            if (entry.startsWith(".")) {
                String suffix = entry.substring(1);
                if (host.equals(suffix) || host.endsWith(entry)) {
                    return true;
                }
                continue;
            }
            if (entry.startsWith("*")) {
                String suffix = entry.substring(1);
                if (!suffix.startsWith(".")) {
                    continue;
                }
                String bare = suffix.substring(1);
                if (host.equals(bare) || host.endsWith(suffix)) {
                    return true;
                }
                continue;
            }
            if (host.equals(entry)) {
                return true;
            }
            if (IPV4_LITERAL.matcher(entry).matches()) {
                continue;
            }
        }
        return false;
    }
    public static String normalizeHost(String raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim().toLowerCase(Locale.ROOT);
        while (value.endsWith(".")) {
            value = value.substring(0, value.length() - 1);
        }
        if (value.isEmpty()) {
            return null;
        }
        return value;
    }
    public static List<String> canonicalize(List<String> noProxyEntries) {
        if (noProxyEntries == null) {
            return List.of();
        }
        return noProxyEntries.stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(entry -> !entry.isEmpty())
                .distinct()
                .toList();
    }
}
