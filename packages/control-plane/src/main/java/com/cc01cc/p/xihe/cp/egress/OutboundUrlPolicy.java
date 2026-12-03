package com.cc01cc.p.xihe.cp.egress;

import org.springframework.beans.factory.annotation.Autowired;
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

    @FunctionalInterface
    interface AddressResolver {
        List<InetAddress> resolve(String host) throws UnknownHostException;
    }

    private final List<EndpointRule> allowedEndpoints;
    private final boolean allowLoopback;
    private final boolean allowPrivate;
    private final List<String> webFetchAllowedHosts;
    private final AddressResolver addressResolver;

    @Autowired
    public OutboundUrlPolicy(
            @Value("${cp.egress.allowed-hosts:}") String allowedHosts,
            @Value("${cp.egress.allow-loopback:false}") boolean allowLoopback,
            @Value("${cp.egress.allow-private:false}") boolean allowPrivate,
            @Value("${cp.egress.web-fetch-allowed-hosts:}") String webFetchAllowedHosts) {
        this(allowedHosts, allowLoopback, allowPrivate, webFetchAllowedHosts,
                OutboundUrlPolicy::resolveByName);
    }

    OutboundUrlPolicy(String allowedHosts, boolean allowLoopback,
            String webFetchAllowedHosts, AddressResolver addressResolver) {
        this(allowedHosts, allowLoopback, false, webFetchAllowedHosts, addressResolver);
    }

    OutboundUrlPolicy(String allowedHosts, boolean allowLoopback, boolean allowPrivate,
            String webFetchAllowedHosts, AddressResolver addressResolver) {
        this.allowedEndpoints = parseEndpointRules(allowedHosts);
        this.allowLoopback = allowLoopback;
        this.allowPrivate = allowPrivate;
        this.webFetchAllowedHosts = parseHosts(webFetchAllowedHosts);
        this.addressResolver = Objects.requireNonNull(addressResolver, "addressResolver");
    }

    public OutboundUrlPolicy(String allowedHosts, boolean allowLoopback) {
        this(allowedHosts, allowLoopback, false, "");
    }

    public OutboundUrlPolicy(
            String allowedHosts, boolean allowLoopback, String webFetchAllowedHosts) {
        this(allowedHosts, allowLoopback, false, webFetchAllowedHosts);
    }

    public OutboundUrlPolicy(String allowedHosts, boolean allowLoopback, boolean allowPrivate) {
        this(allowedHosts, allowLoopback, allowPrivate, "");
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
        return resolveForEndpoint(value, field).target();
    }

    /**
     * Resolve and classify a provider endpoint. The returned address list is
     * frozen by the policy; the transport must not resolve the host again.
     */
    public EndpointResolution resolveForEndpoint(String value, String field) {
        Resolved resolved = resolve(value, field, false);
        if (resolved.addresses().isEmpty()) {
            throw new IllegalArgumentException(field + " DNS lookup returned no addresses");
        }
        URI uri = resolved.uri();
        OutboundTarget target = new OutboundTarget(
                uri, normalizeHost(uri.getHost()), effectivePort(uri),
                resolved.addresses(),
                resolved.endpointClass() == EndpointClass.LOOPBACK);
        return new EndpointResolution(target, resolved.endpointClass());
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
            if (!isHostAllowed(host, uri)) {
                throw new IllegalArgumentException(
                        field + " loopback host:port is not in the configured allowlist");
            }
            return new Resolved(uri, addresses, EndpointClass.LOOPBACK);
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
        EndpointClass endpointClass = addresses.stream().anyMatch(OutboundUrlPolicy::isPrivateAddress)
                ? EndpointClass.PRIVATE : EndpointClass.PUBLIC;
        return new Resolved(uri, addresses, endpointClass);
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
        for (EndpointRule rule : allowedEndpoints) {
            if (rule.matches(uri, host, effectivePort(uri))) {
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

    private static int effectivePort(URI uri) {
        if (uri.getPort() != -1) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    private static List<EndpointRule> parseEndpointRules(String raw) {
        List<EndpointRule> rules = new ArrayList<>();
        if (raw == null || raw.isBlank()) {
            return rules;
        }
        for (String part : raw.split(",")) {
            String entry = part.trim();
            if (entry.isEmpty()) {
                continue;
            }
            try {
                rules.add(parseEndpointRule(entry));
            } catch (RuntimeException invalid) {
                throw new IllegalArgumentException("Invalid egress allowlist entry: " + entry, invalid);
            }
        }
        return List.copyOf(rules);
    }

    private static EndpointRule parseEndpointRule(String entry) {
        if (entry.contains("://")) {
            URI uri = URI.create(entry);
            String host = normalizeHost(uri.getHost());
            if (host.isBlank() || uri.getUserInfo() != null || uri.getQuery() != null
                    || uri.getFragment() != null
                    || (uri.getPath() != null && !uri.getPath().isBlank() && !"/".equals(uri.getPath()))) {
                throw new IllegalArgumentException("origin entries must contain only scheme, host and port");
            }
            String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
            if (!"http".equals(scheme) && !"https".equals(scheme)) {
                throw new IllegalArgumentException("only http and https origins are supported");
            }
            return new EndpointRule(scheme, host, effectivePort(uri));
        }

        String host = entry;
        Integer port = null;
        if (entry.startsWith("[")) {
            int end = entry.indexOf(']');
            if (end < 0) {
                throw new IllegalArgumentException("unterminated IPv6 host");
            }
            host = entry.substring(1, end);
            String remainder = entry.substring(end + 1);
            if (!remainder.isEmpty()) {
                if (!remainder.startsWith(":")) {
                    throw new IllegalArgumentException("invalid IPv6 authority");
                }
                port = parsePort(remainder.substring(1));
            }
        } else {
            int firstColon = entry.indexOf(':');
            int lastColon = entry.lastIndexOf(':');
            if (firstColon > 0 && firstColon == lastColon) {
                host = entry.substring(0, lastColon);
                port = parsePort(entry.substring(lastColon + 1));
            }
        }
        host = normalizeHost(host);
        if (host.isBlank()) {
            throw new IllegalArgumentException("host is required");
        }
        return new EndpointRule(null, host, port);
    }

    private static int parsePort(String value) {
        try {
            int port = Integer.parseInt(value);
            if (port < 1 || port > 65535) {
                throw new IllegalArgumentException("port is out of range");
            }
            return port;
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("port must be numeric", invalid);
        }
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

    private boolean isBlockedAddress(InetAddress address) {
        if (isAlwaysBlockedAddress(address)) {
            return true;
        }
        return isPrivateAddress(address) && !allowPrivate;
    }

    private static boolean isAlwaysBlockedAddress(InetAddress address) {
        if (address.isAnyLocalAddress()
                || address.isLoopbackAddress()
                || address.isLinkLocalAddress()
                || address.isMulticastAddress()) {
            return true;
        }
        byte[] bytes = address.getAddress();
        if (bytes.length == 4) {
            return isAlwaysBlockedIpv4(bytes);
        }
        if (bytes.length == 16) {
            byte[] mapped = mappedIpv4(bytes);
            if (mapped != null) {
                return isAlwaysBlockedIpv4(mapped);
            }
            return isAlwaysBlockedIpv6(bytes);
        }
        return false;
    }

    private static boolean isPrivateAddress(InetAddress address) {
        if (address.isSiteLocalAddress()) {
            return true;
        }
        byte[] bytes = address.getAddress();
        if (bytes.length == 4) {
            return isPrivateIpv4(bytes);
        }
        if (bytes.length == 16) {
            if ((bytes[0] & 0xfe) == 0xfc) {
                return true;
            }
            byte[] mapped = mappedIpv4(bytes);
            return mapped != null && isPrivateIpv4(mapped);
        }
        return false;
    }

    private static byte[] mappedIpv4(byte[] bytes) {
        for (int i = 0; i < 10; i++) {
            if (bytes[i] != 0) {
                return null;
            }
        }
        if ((bytes[10] & 0xff) == 0xff && (bytes[11] & 0xff) == 0xff) {
            return new byte[]{bytes[12], bytes[13], bytes[14], bytes[15]};
        }
        return null;
    }

    private static boolean isAlwaysBlockedIpv4(byte[] bytes) {
        int first = bytes[0] & 0xff;
        int second = bytes[1] & 0xff;
        int third = bytes[2] & 0xff;
        int fourth = bytes[3] & 0xff;
        return first == 0
                || first == 127
                || (first == 100 && second == 100 && third == 100 && fourth == 200)
                || (first == 169 && second == 254)
                || (first == 192 && second == 0)
                || (first == 198 && (second == 18 || second == 19))
                || first >= 224;
    }

    /** AWS IPv6 IMDS lives in an otherwise private ULA range and stays blocked. */
    private static boolean isAlwaysBlockedIpv6(byte[] bytes) {
        return (bytes[0] & 0xff) == 0xfd
                && (bytes[1] & 0xff) == 0x00
                && (bytes[2] & 0xff) == 0x0e
                && (bytes[3] & 0xff) == 0xc2;
    }

    private static boolean isPrivateIpv4(byte[] bytes) {
        int first = bytes[0] & 0xff;
        int second = bytes[1] & 0xff;
        return first == 10
                || (first == 100 && second >= 64 && second <= 127)
                || (first == 172 && second >= 16 && second <= 31)
                || (first == 192 && second == 168);
    }

    public enum EndpointClass {
        PUBLIC,
        LOOPBACK,
        PRIVATE
    }

    public record EndpointResolution(OutboundTarget target, EndpointClass endpointClass) {
        public EndpointResolution {
            if (target == null || endpointClass == null) {
                throw new IllegalArgumentException("endpoint resolution requires a target and class");
            }
        }
    }

    private record EndpointRule(String scheme, String host, Integer port) {
        private boolean matches(URI uri, String candidateHost, int candidatePort) {
            if (scheme != null && (uri.getScheme() == null
                    || !scheme.equalsIgnoreCase(uri.getScheme()))) {
                return false;
            }
            if (port != null && port != candidatePort) {
                return false;
            }
            if (host.startsWith("*.")) {
                String suffix = host.substring(1);
                return candidateHost.length() > suffix.length() && candidateHost.endsWith(suffix);
            }
            return host.equals(candidateHost);
        }
    }

    private record Resolved(URI uri, List<InetAddress> addresses, EndpointClass endpointClass) {
    }
}
