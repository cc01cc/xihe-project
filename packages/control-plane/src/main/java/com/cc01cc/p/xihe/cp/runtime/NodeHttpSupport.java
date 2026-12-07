package com.cc01cc.p.xihe.cp.runtime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.Authenticator;
import java.net.InetSocketAddress;
import java.net.PasswordAuthentication;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;

/** HTTP client construction for managed runtime downloads, including an optional proxy. */
final class NodeHttpSupport {

    private static final Logger log = LoggerFactory.getLogger(NodeHttpSupport.class);

    private NodeHttpSupport() {}

    static HttpClient newHttpClient(String proxyRaw) {
        ProxySettings proxy = parseProxy(proxyRaw);
        return build(proxy == null ? null : new NodeDownloadProxyResolver.Decision(
                proxyRaw == null || proxyRaw.isBlank()
                        ? NodeDownloadProxyResolver.SOURCE_ENVIRONMENT
                        : NodeDownloadProxyResolver.SOURCE_LEGACY_CONFIG,
                "http://" + proxy.host() + ":" + proxy.port(), null, "http",
                proxy.host(), proxy.port(), proxy.username(), proxy.password(),
                java.util.List.of()));
    }

    static HttpClient newHttpClient(NodeDownloadProxyResolver.Decision decision) {
        return build(decision);
    }

    private static HttpClient build(NodeDownloadProxyResolver.Decision decision) {
        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(20))
                .followRedirects(HttpClient.Redirect.NEVER);
        if (decision != null && !decision.direct()) {
            builder.proxy(ProxySelector.of(new InetSocketAddress(decision.host(), decision.port())));
            if (decision.username() != null) {
                builder.authenticator(new Authenticator() {
                    @Override
                    protected PasswordAuthentication getPasswordAuthentication() {
                        if (!RequestorType.PROXY.equals(getRequestorType())) {
                            return null;
                        }
                        return new PasswordAuthentication(decision.username(),
                                decision.password() == null ? new char[0]
                                        : decision.password().toCharArray());
                    }
                });
            }
            log.info("Managed Node downloads use proxy {}:{} source={}",
                    decision.host(), decision.port(), decision.source());
        }
        return builder.build();
    }

    static ProxySettings parseProxy(String configured) {
        String raw = configured;
        if (raw == null || raw.isBlank()) {
            raw = firstNonBlank(System.getenv("HTTPS_PROXY"), System.getenv("https_proxy"),
                    System.getenv("HTTP_PROXY"), System.getenv("http_proxy"));
        }
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            URI uri = URI.create(raw.trim());
            if (uri.getHost() == null || uri.getHost().isBlank()) {
                throw new IllegalArgumentException("proxy host is missing");
            }
            int port = uri.getPort();
            if (port < 0) {
                port = "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 8080;
            }
            String userInfo = uri.getUserInfo();
            String username = null;
            String password = null;
            if (userInfo != null && !userInfo.isBlank()) {
                int separator = userInfo.indexOf(':');
                username = separator < 0 ? userInfo : userInfo.substring(0, separator);
                password = separator < 0 ? "" : userInfo.substring(separator + 1);
            }
            String scheme = uri.getScheme() == null ? "http"
                    : uri.getScheme().toLowerCase(java.util.Locale.ROOT);
            return new ProxySettings(scheme, uri.getHost(), port, username, password);
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException(
                    "cp.mcp.node.proxy or HTTPS_PROXY is not a valid proxy URL", error);
        }
    }

    record ProxySettings(String scheme, String host, int port, String username, String password) {
        static ProxySettings parse(String configured) {
            return parseProxy(configured);
        }

        private static String firstNonBlank(String... values) {
            for (String value : values) {
                if (value != null && !value.isBlank()) {
                    return value;
                }
            }
            return null;
        }
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }
}
