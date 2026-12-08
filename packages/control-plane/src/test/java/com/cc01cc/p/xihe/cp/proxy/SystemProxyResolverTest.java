package com.cc01cc.p.xihe.cp.proxy;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** D-2034: system is the default, direct bypasses the environment, and NO_PROXY is honoured. */
class SystemProxyResolverTest {

    @Test
    void systemUsesTheHttpsProxyForHttpsTargets() throws Exception {
        SystemProxyResolver resolver = SystemProxyResolver.of(Map.of(
                "HTTPS_PROXY", "http://proxy.corp.test:8080"));

        SystemProxyResolver.Resolved resolved =
                resolver.resolve(URI.create("https://api.example.com/v1"));

        assertTrue(resolved.proxied());
        assertEquals("proxy.corp.test", resolved.host());
        assertEquals(8080, resolved.port());
        assertEquals(OutboundProxyMode.SYSTEM, resolver.mode());
    }

    @Test
    void systemWithoutAProxyIsDirect() throws Exception {
        SystemProxyResolver resolver = SystemProxyResolver.of(Map.of());

        SystemProxyResolver.Resolved resolved =
                resolver.resolve(URI.create("https://api.example.com/"));

        assertFalse(resolved.proxied());
        assertEquals("system-no-proxy", resolved.source());
    }

    @Test
    void directNeverReadsTheEnvironment() throws Exception {
        SystemProxyResolver resolver = SystemProxyResolver.of(Map.of(
                "XIHE_OUTBOUND_PROXY_MODE", "direct",
                "HTTPS_PROXY", "http://proxy.corp.test:8080"));

        SystemProxyResolver.Resolved resolved =
                resolver.resolve(URI.create("https://api.example.com/"));

        assertFalse(resolved.proxied());
        assertEquals("direct", resolved.source());
    }

    @Test
    void noProxyMatchesSuffixesAndExplicitPorts() throws Exception {
        SystemProxyResolver resolver = SystemProxyResolver.of(Map.of(
                "HTTPS_PROXY", "http://proxy.corp.test:8080",
                "NO_PROXY", ".internal.test,example.org:8443"));

        assertFalse(resolver.resolve(URI.create("https://api.internal.test/")).proxied());
        assertFalse(resolver.resolve(URI.create("https://example.org:8443/")).proxied());
        assertTrue(resolver.resolve(URI.create("https://example.org/")).proxied());
    }

    @Test
    void proxyCredentialsAreRejectedInsteadOfSilentlyDropped() {
        SystemProxyResolver resolver = SystemProxyResolver.of(Map.of(
                "HTTPS_PROXY", "http://user:secret@proxy.corp.test:8080"));

        OutboundProxyException failure = assertThrows(OutboundProxyException.class,
                () -> resolver.resolve(URI.create("https://api.example.com/")));
        assertEquals(OutboundProxyException.AUTH_UNSUPPORTED, failure.code());
        assertFalse(failure.getMessage().contains("secret"));
    }

    @Test
    void invalidModeIsAConfigurationErrorNotASilentFallback() {
        SystemProxyResolver resolver = SystemProxyResolver.of(Map.of(
                "XIHE_OUTBOUND_PROXY_MODE", "auto"));

        OutboundProxyException failure = assertThrows(OutboundProxyException.class,
                () -> resolver.resolve(URI.create("https://api.example.com/")));
        assertEquals(OutboundProxyException.MODE_INVALID, failure.code());
    }
}
