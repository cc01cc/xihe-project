package com.cc01cc.p.xihe.cp.provider;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Builds provider transport headers without letting connection metadata own
 * authentication. Authorization is injected only by the CP credential path.
 */
public final class ProviderTransportHeaders {

    private static final Pattern TOKEN = Pattern.compile("[!#$%&'*+.^_`|~0-9A-Za-z-]+");
    private static final Set<String> RESERVED = Set.of(
            "authorization",
            "proxy-authorization",
            "cookie",
            "set-cookie",
            "x-api-key",
            "api-key",
            "host",
            "content-length",
            "connection",
            "transfer-encoding",
            "trailer",
            "upgrade",
            "keep-alive",
            "te");

    private ProviderTransportHeaders() {
    }

    public static Map<String, String> acceptJson() {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Accept", "application/json");
        return headers;
    }

    public static Map<String, String> withBearer(
            Map<String, String> base, String bearerToken) {
        Map<String, String> headers = validatedCopy(base);
        if (bearerToken != null && !bearerToken.isBlank()) {
            headers.put("Authorization", requireValue(
                    "Authorization", "Bearer " + bearerToken));
        }
        return headers;
    }

    public static Map<String, String> withCustom(
            Map<String, String> base, Map<String, String> custom) {
        Map<String, String> headers = validatedCopy(base);
        headers.putAll(custom(custom));
        return headers;
    }

    /** Validate and copy a connection's non-sensitive static headers. */
    public static Map<String, String> custom(Map<String, String> custom) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (custom == null) {
            return headers;
        }
        custom.forEach((name, value) -> headers.put(
                requireName(name), requireValue(name, value)));
        return headers;
    }

    private static Map<String, String> validatedCopy(Map<String, String> base) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (base == null) {
            return headers;
        }
        base.forEach((name, value) -> headers.put(
                requireName(name), requireValue(name, value)));
        return headers;
    }

    private static String requireName(String name) {
        Objects.requireNonNull(name, "header name");
        if (!TOKEN.matcher(name).matches()) {
            throw new IllegalArgumentException("invalid provider transport header name");
        }
        if (RESERVED.contains(name.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException(
                    "provider transport headers cannot set " + name);
        }
        return name;
    }

    private static String requireValue(String name, String value) {
        Objects.requireNonNull(value, "header value");
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            if (character == '\r' || character == '\n'
                    || (character < 0x20 && character != '\t') || character == 0x7f) {
                throw new IllegalArgumentException(
                        "invalid control character in provider transport header " + name);
            }
        }
        return value;
    }
}
