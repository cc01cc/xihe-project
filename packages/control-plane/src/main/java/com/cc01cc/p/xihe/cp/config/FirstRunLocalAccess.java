package com.cc01cc.p.xihe.cp.config;

import jakarta.servlet.http.HttpServletRequest;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

public final class FirstRunLocalAccess {
    static final String ENV_NAME_KEY = "XIHE_ENV";
    static final String PROD_ENV = "prod";
    private static final Set<String> LOOPBACK_HOSTS = Set.of("127.0.0.1", "localhost", "[::1]", "::1");
    private static final Pattern IP_LITERAL = Pattern.compile("^[0-9A-Fa-f:.]+$");
    private FirstRunLocalAccess() {}
    public static String envValue(String key) {
        String property = System.getProperty(key);
        return property != null ? property : System.getenv(key);
    }
    public static Optional<String> denial(HttpServletRequest request, Function<String, String> env) {
        return denial(request, env, false);
    }
    public static Optional<String> denial(HttpServletRequest request, Function<String, String> env,
                                          boolean allowProd) {
        if (!allowProd && PROD_ENV.equalsIgnoreCase(trim(env.apply(ENV_NAME_KEY)))) {
            return Optional.of("prod");
        }
        if (!isLoopbackAddress(request.getRemoteAddr())) {
            return Optional.of("peer");
        }
        String host = hostOnly(request.getHeader("Host"));
        if (host == null || !LOOPBACK_HOSTS.contains(host)) {
            return Optional.of("host");
        }
        String origin = request.getHeader("Origin");
        if (origin != null && !origin.isBlank() && !isLoopbackOrigin(origin)) {
            return Optional.of("origin");
        }
        return Optional.empty();
    }
    private static boolean isLoopbackAddress(String address) {
        if (address == null || address.isBlank() || !IP_LITERAL.matcher(address).matches()) {
            return false;
        }
        try {
            return InetAddress.getByName(address).isLoopbackAddress();
        } catch (UnknownHostException e) {
            return false;
        }
    }
    private static String hostOnly(String header) {
        if (header == null) {
            return null;
        }
        String value = header.trim().toLowerCase(Locale.ROOT);
        if (value.isEmpty()) {
            return null;
        }
        if (value.startsWith("[")) {
            int end = value.indexOf(']');
            return end < 0 ? null : value.substring(0, end + 1);
        }
        int colon = value.lastIndexOf(':');
        if (colon > 0 && value.indexOf(':') == colon
                && value.substring(colon + 1).chars().allMatch(Character::isDigit)) {
            return value.substring(0, colon);
        }
        return value;
    }
    private static boolean isLoopbackOrigin(String origin) {
        String value = origin.trim().toLowerCase(Locale.ROOT);
        int schemeEnd = value.indexOf("://");
        if (schemeEnd < 0) {
            return false;
        }
        String scheme = value.substring(0, schemeEnd);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            return false;
        }
        String authority = value.substring(schemeEnd + 3);
        int path = authority.indexOf('/');
        if (path >= 0) {
            authority = authority.substring(0, path);
        }
        String host = hostOnly(authority);
        return host != null && LOOPBACK_HOSTS.contains(host);
    }
    private static String trim(String value) {
        return value == null ? null : value.trim();
    }
}
