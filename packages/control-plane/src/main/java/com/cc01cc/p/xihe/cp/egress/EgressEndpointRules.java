package com.cc01cc.p.xihe.cp.egress;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Parsing and matching for the provider egress allowlist. */
final class EgressEndpointRules {

    private EgressEndpointRules() {}

    static List<EndpointRule> parse(String raw) {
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
                rules.add(parseEntry(entry));
            } catch (RuntimeException invalid) {
                throw new IllegalArgumentException("Invalid egress allowlist entry: " + entry, invalid);
            }
        }
        return List.copyOf(rules);
    }

    static EndpointRule parseEntry(String entry) {
        if (entry.contains("://")) {
            URI uri = URI.create(entry);
            String host = normalizeHost(uri.getHost());
            if (host.isBlank()) {
                // A wildcard origin (`https://*.trusted.example`) is a valid rule shape but not a
                // parseable URI authority; the matcher supports it, so recover the host here.
                String authority = uri.getRawAuthority();
                if (authority != null && authority.startsWith("*.")) {
                    host = normalizeHost(authority);
                }
            }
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
        if (host.contains("/") || host.contains("?") || host.contains("#")
                || host.contains("@")) {
            // A bare entry is scheme-less; it still may not smuggle a path/query/userinfo.
            throw new IllegalArgumentException("origin entries must contain only host and port");
        }
        return new EndpointRule(null, host, port);
    }

    static List<String> parseHosts(String raw) {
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

    static int effectivePort(URI uri) {
        if (uri.getPort() != -1) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    static String normalizeHost(String host) {
        if (host == null) {
            return "";
        }
        String normalized = host.trim().toLowerCase(Locale.ROOT);
        if (normalized.startsWith("[") && normalized.endsWith("]")) {
            normalized = normalized.substring(1, normalized.length() - 1);
        }
        return normalized;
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

    record EndpointRule(String scheme, String host, Integer port) {
        boolean matches(URI uri, String candidateHost, int candidatePort) {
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
}
