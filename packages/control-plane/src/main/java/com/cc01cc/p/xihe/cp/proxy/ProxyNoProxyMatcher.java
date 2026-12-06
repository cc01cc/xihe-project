package com.cc01cc.p.xihe.cp.proxy;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * {@code noProxy} matching for one registry entry.
 *
 * <p>Supported entries, checked in this order for one target host:
 * <ul>
 *   <li>{@code *} — matches every host; a deliberate opt-out, not an empty-list accident;</li>
 *   <li>exact host (case-insensitive);</li>
 *   <li>suffix form {@code .example.com} or {@code *.example.com} — matches the bare domain and
 *       every subdomain, never a string that merely contains the suffix;</li>
 *   <li>IPv4 / IPv6 literal — exact match only, no CIDR range, so a typo cannot silently widen.</li>
 * </ul>
 *
 * <p>No CIDR support is intentional for this foundation slice: the acceptance list names "noProxy
 * matching" and this foundation avoids pretending a half-parsed CIDR is a match. Anything
 * unrecognised is treated as a literal and will simply not match, which is fail-closed for bypass
 * decisions: an entry nobody understands must not widen {@code noProxy}.</p>
 */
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

    /** Hostname normalization shared by every caller: trim, lowercase, drop a trailing dot. */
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

    /** Null-safe list copy; the registry stores a canonical, trimmed list. */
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
