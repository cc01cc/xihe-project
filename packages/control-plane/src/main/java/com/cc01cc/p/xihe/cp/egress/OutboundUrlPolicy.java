package com.cc01cc.p.xihe.cp.egress;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Shared structural policy for CP-originated provider and discovery requests.
 *
 * <p>The policy deliberately separates URL shape, host allowlisting and DNS
 * address classification. Callers may allow an unresolvable host while saving a
 * connection, but the HTTP path must use {@code allowUnresolvable=false} so a
 * transient DNS failure is not mistaken for a trusted public endpoint.
 */
@Component
public class OutboundUrlPolicy {

    private final List<String> allowedHosts;
    private final boolean allowLoopback;

    public OutboundUrlPolicy(
            @Value("${cp.egress.allowed-hosts:}") String allowedHosts,
            @Value("${cp.egress.allow-loopback:false}") boolean allowLoopback) {
        this.allowedHosts = parseHosts(allowedHosts);
        this.allowLoopback = allowLoopback;
    }

    /**
     * Validate an outbound URL before it is persisted or used.
     *
     * @param allowUnresolvable true while saving a connection whose DNS may not
     *                          be available in the editing environment
     */
    public URI requireSafe(String value, String field, boolean allowUnresolvable) {
        URI uri;
        try {
            uri = URI.create(value == null ? "" : value.trim());
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException(field + " must be a valid URL", invalid);
        }

        String scheme = uri.getScheme() == null
                ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = normalizeHost(uri.getHost());
        if (host.isBlank()) {
            throw new IllegalArgumentException(field + " must be an absolute URL with a host");
        }
        if (uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null) {
            throw new IllegalArgumentException(
                    field + " must not contain credentials, query or fragment");
        }
        boolean loopback = isLoopbackHost(host);
        boolean https = "https".equals(scheme);
        boolean localHttp = "http".equals(scheme) && loopback && allowLoopback;
        if (!https && !localHttp) {
            throw new IllegalArgumentException(
                    field + " must use HTTPS; HTTP is allowed only for explicit loopback development");
        }
        if (!isHostAllowed(host)) {
            throw new IllegalArgumentException(field + " host is not in the configured allowlist");
        }
        if (loopback) {
            if (!allowLoopback) {
                throw new IllegalArgumentException(field + " loopback targets are disabled");
            }
            return uri;
        }

        try {
            InetAddress[] addresses = InetAddress.getAllByName(host);
            for (InetAddress address : addresses) {
                if (isBlockedAddress(address)) {
                    throw new IllegalArgumentException(
                            field + " resolves to a private, loopback, link-local or metadata address");
                }
            }
        } catch (UnknownHostException unresolvable) {
            if (!allowUnresolvable) {
                throw new IllegalArgumentException(field + " DNS lookup failed", unresolvable);
            }
        }
        return uri;
    }

    public boolean isSameOrigin(URI first, URI second) {
        return Objects.equals(origin(first), origin(second));
    }

    public boolean isCrossOrigin(URI first, URI second) {
        return !isSameOrigin(first, second);
    }

    private boolean isHostAllowed(String host) {
        if (allowedHosts.isEmpty()) {
            return true;
        }
        for (String allowed : allowedHosts) {
            if (host.equals(allowed)
                    || (allowed.startsWith("*.") && host.endsWith(allowed.substring(1)))) {
                return true;
            }
        }
        return false;
    }

    private static String origin(URI uri) {
        if (uri == null || uri.getScheme() == null || uri.getHost() == null) {
            return null;
        }
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        String host = normalizeHost(uri.getHost());
        int port = uri.getPort();
        if (port == -1) {
            port = "https".equals(scheme) ? 443 : 80;
        }
        return scheme + "://" + host + ":" + port;
    }

    private static List<String> parseHosts(String raw) {
        List<String> hosts = new ArrayList<>();
        if (raw == null || raw.isBlank()) {
            return hosts;
        }
        for (String part : raw.split(",")) {
            String normalized = part.trim().toLowerCase(Locale.ROOT);
            if (!normalized.isEmpty()) {
                hosts.add(normalized);
            }
        }
        return List.copyOf(hosts);
    }

    private static String normalizeHost(String host) {
        if (host == null) {
            return "";
        }
        String normalized = host.trim().toLowerCase(Locale.ROOT);
        if (normalized.startsWith("[") && normalized.endsWith("]")) {
            normalized = normalized.substring(1, normalized.length() - 1);
        }
        return normalized;
    }

    private static boolean isLoopbackHost(String host) {
        return "localhost".equals(host)
                || "::1".equals(host)
                || "0:0:0:0:0:0:0:1".equals(host)
                || host.matches("127\\.(?:\\d{1,3}\\.){2}\\d{1,3}");
    }

    private static boolean isBlockedAddress(InetAddress address) {
        if (address.isAnyLocalAddress()
                || address.isLoopbackAddress()
                || address.isLinkLocalAddress()
                || address.isSiteLocalAddress()
                || address.isMulticastAddress()) {
            return true;
        }
        byte[] bytes = address.getAddress();
        if (bytes.length == 4) {
            return isBlockedIpv4(bytes);
        }
        if (bytes.length == 16) {
            // IPv6 unique-local fc00::/7.
            if ((bytes[0] & 0xfe) == 0xfc) {
                return true;
            }
            // IPv4-mapped IPv6 (::ffff:a.b.c.d).
            boolean mapped = true;
            for (int i = 0; i < 10; i++) {
                if (bytes[i] != 0) {
                    mapped = false;
                    break;
                }
            }
            if (mapped && (bytes[10] & 0xff) == 0xff && (bytes[11] & 0xff) == 0xff) {
                return isBlockedIpv4(new byte[]{bytes[12], bytes[13], bytes[14], bytes[15]});
            }
        }
        return false;
    }

    private static boolean isBlockedIpv4(byte[] bytes) {
        int first = bytes[0] & 0xff;
        int second = bytes[1] & 0xff;
        return first == 0
                || first == 10
                || first == 127
                || (first == 100 && second >= 64 && second <= 127)
                || (first == 169 && second == 254)
                || (first == 172 && second >= 16 && second <= 31)
                || (first == 192 && second == 168)
                || (first == 192 && second == 0)
                || (first == 198 && (second == 18 || second == 19))
                || first >= 224;
    }
}
