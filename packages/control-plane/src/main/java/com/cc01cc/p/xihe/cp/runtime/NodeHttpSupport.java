package com.cc01cc.p.xihe.cp.runtime;

import com.cc01cc.p.xihe.cp.proxy.SystemProxyResolver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.Authenticator;
import java.net.InetSocketAddress;
import java.net.PasswordAuthentication;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;

/** HTTP client construction for managed runtime downloads, including the system/direct mode. */
final class NodeHttpSupport {

    private static final Logger log = LoggerFactory.getLogger(NodeHttpSupport.class);

    private NodeHttpSupport() {}

    static HttpClient newHttpClient() {
        return newHttpClient(new NodeDownloadProxyResolver.Decision(
                NodeDownloadProxyResolver.SOURCE_ENVIRONMENT, NodeDownloadProxyResolver.Kind.SYSTEM,
                "system", null, null, null, 0, null, null, List.of()),
                SystemProxyResolver.fromEnvironment());
    }

    static HttpClient newHttpClient(NodeDownloadProxyResolver.Decision decision) {
        return newHttpClient(decision, SystemProxyResolver.fromEnvironment());
    }

    static HttpClient newHttpClient(NodeDownloadProxyResolver.Decision decision,
                                    SystemProxyResolver systemProxies) {
        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(20))
                .followRedirects(HttpClient.Redirect.NEVER);
        if (decision != null && decision.registry()) {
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
            log.info("Managed Node downloads use registry proxy {}:{} source={}",
                    decision.host(), decision.port(), decision.source());
        } else if (decision != null && decision.system()) {
            builder.proxy(new SystemProxySelector(systemProxies));
            log.info("Managed Node downloads use system proxy mode source={}", systemProxies.mode());
        }
        return builder.build();
    }

    /**
     * One selector for the whole client. It consults the single CP resolver per request, so
     * NO_PROXY matching and the system/no-system fallback stay in one place.
     */
    private static final class SystemProxySelector extends ProxySelector {
        private final SystemProxyResolver resolver;

        private SystemProxySelector(SystemProxyResolver resolver) {
            this.resolver = resolver;
        }

        @Override
        public List<Proxy> select(URI uri) {
            try {
                SystemProxyResolver.Resolved resolved = resolver.resolve(uri);
                if (!resolved.proxied()) {
                    return List.of(Proxy.NO_PROXY);
                }
                return List.of(new Proxy(Proxy.Type.HTTP,
                        InetSocketAddress.createUnresolved(resolved.host(), resolved.port())));
            } catch (IOException failure) {
                throw new IllegalStateException(
                        "system proxy configuration is invalid: " + failure.getMessage(), failure);
            }
        }

        @Override
        public void connectFailed(URI uri, SocketAddress address, IOException failure) {
            log.warn("Managed Node download proxy connection failed target={} error={}",
                    uri == null ? "" : uri.getHost(), failure.getClass().getSimpleName());
        }
    }
}
