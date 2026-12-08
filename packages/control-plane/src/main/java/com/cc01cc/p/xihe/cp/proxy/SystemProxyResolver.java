package com.cc01cc.p.xihe.cp.proxy;

import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * D-2034: the single CP resolver for the host's static HTTP(S) proxy environment.
 *
 * <p>This class is the only place in CP that reads {@code HTTP_PROXY}, {@code HTTPS_PROXY} or
 * {@code NO_PROXY}. Every egress that supports the MVP mode passes through it; callers never
 * parse the environment themselves. Only an {@code http://} proxy endpoint is accepted: HTTPS
 * targets still use an HTTP CONNECT tunnel, which is what the environment variables describe.
 * Explicit proxy credentials are rejected instead of being silently dropped.</p>
 */
@Component
public class SystemProxyResolver {

    private final OutboundProxyMode mode;
    private final String httpsProxy;
    private final String httpProxy;
    private final List<String> noProxy;
    private final OutboundProxyException configError;

    /** The resolved egress for one target. {@code host} is null when the request is direct. */
    public record Resolved(String source, String host, int port) {
        public boolean proxied() {
            return host != null;
        }

        public static Resolved direct(String source) {
            return new Resolved(source, null, 0);
        }
    }

    public SystemProxyResolver() {
        this(System.getenv());
    }

    SystemProxyResolver(Map<String, String> environment) {
        Map<String, String> env = environment == null ? Map.of() : environment;
        OutboundProxyMode parsedMode = OutboundProxyMode.SYSTEM;
        OutboundProxyException modeError = null;
        try {
            parsedMode = OutboundProxyMode.fromEnvironment(env);
        } catch (IllegalArgumentException invalid) {
            modeError = OutboundProxyException.modeInvalid(invalid.getMessage(), invalid);
        }
        this.mode = parsedMode;
        this.httpsProxy = firstNonBlank(env.get("HTTPS_PROXY"), env.get("https_proxy"));
        this.httpProxy = firstNonBlank(env.get("HTTP_PROXY"), env.get("http_proxy"));
        this.noProxy = parseNoProxy(
                firstNonBlank(env.get("NO_PROXY"), env.get("no_proxy")));
        this.configError = modeError;
    }

    /** Single environment-backed instance for callers that are not Spring beans. */
    public static SystemProxyResolver fromEnvironment() {
        return new SystemProxyResolver();
    }

    /** Explicit map for tests and for callers that already captured a configuration snapshot. */
    public static SystemProxyResolver of(Map<String, String> environment) {
        return new SystemProxyResolver(environment);
    }

    public OutboundProxyMode mode() {
        return mode;
    }

    public Resolved resolve(URI target) throws OutboundProxyException {
        if (configError != null) {
            throw configError;
        }
        if (target == null || target.getHost() == null) {
            throw OutboundProxyException.urlInvalid("outbound target has no host", null);
        }
        if (mode == OutboundProxyMode.DIRECT) {
            return Resolved.direct("direct");
        }
        int port = effectivePort(target);
        if (matchesNoProxy(target.getHost(), port)) {
            return Resolved.direct("no_proxy");
        }
        String raw = "https".equalsIgnoreCase(target.getScheme()) ? httpsProxy : httpProxy;
        if (raw == null) {
            return Resolved.direct("system-no-proxy");
        }
        ProxyEndpoint endpoint = parseProxy(raw);
        return new Resolved("system", endpoint.host(), endpoint.port());
    }

    /** Exposed for settings read models: does the host currently define a usable system proxy? */
    public boolean systemProxyConfigured() {
        return httpsProxy != null || httpProxy != null;
    }

    public String environmentSummary() {
        if (configError != null) {
            return configError.code();
        }
        if (!systemProxyConfigured()) {
            return "none";
        }
        List<String> values = new ArrayList<>();
        if (httpsProxy != null) {
            values.add("HTTPS_PROXY");
        }
        if (httpProxy != null) {
            values.add("HTTP_PROXY");
        }
        if (!noProxy.isEmpty()) {
            values.add("NO_PROXY");
        }
        return String.join(",", values);
    }

    private record ProxyEndpoint(String host, int port) {}

    private static ProxyEndpoint parseProxy(String raw) throws OutboundProxyException {
        URI uri;
        try {
            uri = URI.create(raw.trim());
        } catch (IllegalArgumentException invalid) {
            throw OutboundProxyException.urlInvalid(
                    "system proxy is not a valid URL", null);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme)) {
            throw OutboundProxyException.schemeUnsupported(
                    "system proxy must use http:// (HTTPS targets still use CONNECT)");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw OutboundProxyException.urlInvalid("system proxy host is missing", null);
        }
        if (uri.getUserInfo() != null && !uri.getUserInfo().isBlank()) {
            throw OutboundProxyException.authUnsupported(
                    "system proxy credentials are not supported in this MVP");
        }
        String path = uri.getRawPath();
        if (path != null && !path.isBlank() && !"/".equals(path)) {
            throw OutboundProxyException.urlInvalid(
                    "system proxy must not contain a path", null);
        }
        if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw OutboundProxyException.urlInvalid(
                    "system proxy must not contain a query or fragment", null);
        }
        int port = uri.getPort() >= 0 ? uri.getPort() : 80;
        if (port < 1 || port > 65535) {
            throw OutboundProxyException.urlInvalid("system proxy port is out of range", null);
        }
        String host = uri.getHost();
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        return new ProxyEndpoint(host, port);
    }

    private boolean matchesNoProxy(String rawHost, int targetPort) {
        if (noProxy.isEmpty()) {
            return false;
        }
        String host = normalizeHost(rawHost);
        for (String rawEntry : noProxy) {
            String entry = rawEntry.trim().toLowerCase(Locale.ROOT);
            if (entry.isEmpty()) {
                continue;
            }
            if ("*".equals(entry)) {
                return true;
            }
            int entryPort = -1;
            String entryHost = entry;
            if (!entry.startsWith("[") && entry.indexOf(':') >= 0
                    && entry.indexOf(':') == entry.lastIndexOf(':')) {
                int split = entry.lastIndexOf(':');
                String portText = entry.substring(split + 1);
                if (!portText.isEmpty() && portText.chars().allMatch(Character::isDigit)) {
                    try {
                        entryPort = Integer.parseInt(portText);
                        entryHost = entry.substring(0, split);
                    } catch (NumberFormatException ignored) {
                        entryPort = -1;
                    }
                }
            }
            if (entryPort >= 0 && entryPort != targetPort) {
                continue;
            }
            if (entryHost.startsWith(".")) {
                if (host.equals(entryHost.substring(1)) || host.endsWith(entryHost)) {
                    return true;
                }
                continue;
            }
            if (entryHost.startsWith("*.")) {
                String suffix = entryHost.substring(1);
                if (host.equals(suffix.substring(1)) || host.endsWith(suffix)) {
                    return true;
                }
                continue;
            }
            if (entryHost.contains("/") && matchesIpv4Cidr(host, entryHost)) {
                return true;
            }
            if (host.equals(normalizeHost(entryHost))) {
                return true;
            }
        }
        return false;
    }

    private static int effectivePort(URI target) {
        if (target.getPort() >= 0) {
            return target.getPort();
        }
        return "http".equalsIgnoreCase(target.getScheme()) ? 80 : 443;
    }

    private static boolean matchesIpv4Cidr(String host, String cidr) {
        int slash = cidr.indexOf('/');
        if (slash < 0) {
            return false;
        }
        String network = cidr.substring(0, slash);
        String prefixText = cidr.substring(slash + 1);
        long hostValue;
        long networkValue;
        int prefix;
        try {
            hostValue = ipv4Value(host);
            networkValue = ipv4Value(network);
            prefix = Integer.parseInt(prefixText);
        } catch (IllegalArgumentException invalid) {
            return false;
        }
        if (prefix < 0 || prefix > 32) {
            return false;
        }
        long mask = prefix == 0 ? 0L : (0xFFFFFFFFL << (32 - prefix)) & 0xFFFFFFFFL;
        return (hostValue & mask) == (networkValue & mask);
    }

    private static long ipv4Value(String raw) {
        String[] parts = raw.split("\\.", -1);
        if (parts.length != 4) {
            throw new IllegalArgumentException("not an IPv4 literal");
        }
        long value = 0;
        for (String part : parts) {
            int octet = Integer.parseInt(part);
            if (octet < 0 || octet > 255) {
                throw new IllegalArgumentException("IPv4 octet out of range");
            }
            value = (value << 8) | octet;
        }
        return value;
    }

    private static List<String> parseNoProxy(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<String> entries = new ArrayList<>();
        for (String part : raw.split("[,\\s]+")) {
            if (!part.isBlank()) {
                entries.add(part.trim());
            }
        }
        return List.copyOf(entries);
    }

    private static String normalizeHost(String raw) {
        if (raw == null) {
            return "";
        }
        String value = raw.trim().toLowerCase(Locale.ROOT);
        while (value.endsWith(".")) {
            value = value.substring(0, value.length() - 1);
        }
        if (value.startsWith("[") && value.endsWith("]")) {
            value = value.substring(1, value.length() - 1);
        }
        return value;
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }
        return null;
    }
}
