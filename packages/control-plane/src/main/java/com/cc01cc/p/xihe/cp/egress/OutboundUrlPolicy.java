package com.cc01cc.p.xihe.cp.egress;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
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

    @FunctionalInterface
    interface AddressResolver {
        List<InetAddress> resolve(String host) throws UnknownHostException;
    }

    private final List<String> allowedHosts;
    private final boolean allowLoopback;
    private final List<String> catalogOrigins;
    private final List<String> webFetchAllowedHosts;
    private final AddressResolver addressResolver;

    @Autowired
    public OutboundUrlPolicy(
            @Value("${cp.egress.allowed-hosts:}") String allowedHosts,
            @Value("${cp.egress.allow-loopback:false}") boolean allowLoopback,
            @Value("${cp.egress.web-fetch-allowed-hosts:}") String webFetchAllowedHosts) {
        this(allowedHosts, allowLoopback, webFetchAllowedHosts, OutboundUrlPolicy::resolveByName);
    }

    OutboundUrlPolicy(String allowedHosts, boolean allowLoopback,
            String webFetchAllowedHosts, AddressResolver addressResolver) {
        this.allowedHosts = parseHosts(allowedHosts);
        this.allowLoopback = allowLoopback;
        this.catalogOrigins = loadCatalogOrigins();
        this.webFetchAllowedHosts = parseHosts(webFetchAllowedHosts);
        this.addressResolver = Objects.requireNonNull(addressResolver, "addressResolver");
    }

    public OutboundUrlPolicy(String allowedHosts, boolean allowLoopback) {
        this(allowedHosts, allowLoopback, "");
    }

    /**
     * Validate an outbound URL before it is persisted or used.
     *
     * @param allowUnresolvable true while saving a connection whose DNS may not
     *                          be available in the editing environment
     */
    public URI requireSafe(String value, String field, boolean allowUnresolvable) {
        return resolve(value, field, allowUnresolvable).uri();
    }

    /**
     * Resolve a URL for an actual outbound connection and freeze every address
     * the policy accepted. The transport must connect to one of these addresses
     * without resolving the host again.
     */
    public OutboundTarget resolveForConnection(String value, String field) {
        Resolved resolved = resolve(value, field, false);
        if (resolved.addresses().isEmpty()) {
            throw new IllegalArgumentException(field + " DNS lookup returned no addresses");
        }
        URI uri = resolved.uri();
        return new OutboundTarget(uri, normalizeHost(uri.getHost()), effectivePort(uri),
                resolved.addresses(), resolved.loopback());
    }

    /**
     * web_fetch target policy. This is deliberately separate from the provider
     * egress allowlist: an operator approving an LLM inference origin must not
     * implicitly approve arbitrary public content fetching, and vice versa.
     *
     * <p>Returned hosts are the normalized allowlist entries the Runtime should
     * enforce. An empty list is a valid configuration state, but callers must
     * fail closed instead of treating it as "allow all".</p>
     */
    public List<String> webFetchAllowedHosts() {
        return webFetchAllowedHosts;
    }

    private Resolved resolve(String value, String field, boolean allowUnresolvable) {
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
        if (loopback) {
            if (!allowLoopback) {
                throw new IllegalArgumentException(field + " loopback targets are disabled");
            }
            List<InetAddress> addresses = lookup(host, field, allowUnresolvable);
            for (InetAddress address : addresses) {
                if (!address.isLoopbackAddress()) {
                    throw new IllegalArgumentException(
                            field + " loopback host resolves to a non-loopback address");
                }
            }
            return new Resolved(uri, addresses, true);
        }

        List<InetAddress> addresses = lookup(host, field, allowUnresolvable);
        for (InetAddress address : addresses) {
            if (isBlockedAddress(address)) {
                throw new IllegalArgumentException(
                        field + " resolves to a private, loopback, link-local or metadata address");
            }
        }
        if (!isHostAllowed(host, uri)) {
            throw new IllegalArgumentException(field + " host is not in the configured allowlist");
        }
        return new Resolved(uri, addresses, false);
    }

    private List<InetAddress> lookup(String host, String field, boolean allowUnresolvable) {
        try {
            return List.copyOf(addressResolver.resolve(host));
        } catch (UnknownHostException unresolvable) {
            if (!allowUnresolvable) {
                throw new IllegalArgumentException(field + " DNS lookup failed", unresolvable);
            }
            return List.of();
        }
    }

    private static List<InetAddress> resolveByName(String host) throws UnknownHostException {
        return List.of(InetAddress.getAllByName(host));
    }

    public boolean isSameOrigin(URI first, URI second) {
        return Objects.equals(origin(first), origin(second));
    }

    public boolean isCrossOrigin(URI first, URI second) {
        return !isSameOrigin(first, second);
    }

    private boolean isHostAllowed(String host, URI uri) {
        if (catalogOrigins.contains(origin(uri))) {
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

    private static List<String> loadCatalogOrigins() {
        try (InputStream input = OutboundUrlPolicy.class.getClassLoader()
                .getResourceAsStream("provider-catalog/providers.json")) {
            if (input == null) {
                throw new IllegalStateException("Provider catalog is missing");
            }
            List<String> hosts = new ArrayList<>();
            collectCatalogHosts(new ObjectMapper().readTree(input), hosts);
            return List.copyOf(hosts);
        } catch (IOException invalid) {
            throw new IllegalStateException("Cannot load provider catalog", invalid);
        }
    }

    private static void collectCatalogHosts(JsonNode node, List<String> hosts) {
        if (node.isObject()) {
            JsonNode base = node.get("defaultBaseUrl");
            if (base != null && base.isTextual()) {
                URI uri = URI.create(base.asText());
                if ("https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null) {
                    hosts.add(origin(uri));
                }
            }
            node.elements().forEachRemaining(child -> collectCatalogHosts(child, hosts));
        } else if (node.isArray()) {
            node.elements().forEachRemaining(child -> collectCatalogHosts(child, hosts));
        }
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

    private static int effectivePort(URI uri) {
        if (uri.getPort() != -1) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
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

    private record Resolved(URI uri, List<InetAddress> addresses, boolean loopback) {
    }
}
