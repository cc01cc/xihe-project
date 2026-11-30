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
        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(20))
                .followRedirects(HttpClient.Redirect.NEVER);
        ProxySettings proxy = ProxySettings.parse(proxyRaw);
        if (proxy != null) {
            builder.proxy(ProxySelector.of(new InetSocketAddress(proxy.host(), proxy.port())));
            if (proxy.username() != null) {
                builder.authenticator(new Authenticator() {
                    @Override
                    protected PasswordAuthentication getPasswordAuthentication() {
                        if (!RequestorType.PROXY.equals(getRequestorType())) {
                            return null;
                        }
                        return new PasswordAuthentication(proxy.username(),
                                proxy.password() == null ? new char[0]
                                        : proxy.password().toCharArray());
                    }
                });
            }
            log.info("Managed Node downloads use proxy {}:{}", proxy.host(), proxy.port());
        }
        return builder.build();
    }

    record ProxySettings(String host, int port, String username, String password) {
        static ProxySettings parse(String configured) {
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
                return new ProxySettings(uri.getHost(), port, username, password);
            } catch (IllegalArgumentException error) {
                throw new IllegalStateException(
                        "cp.mcp.node.proxy or HTTPS_PROXY is not a valid proxy URL", error);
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
}
