package com.cc01cc.p.xihe.cp.proxy;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** D-2004 §2: noProxy matches only the forms it claims; an unrecognized entry never widens bypass. */
class ProxyNoProxyMatcherTest {

    @Test
    void emptyOrNullEntriesNeverMatch() {
        assertFalse(ProxyNoProxyMatcher.matches(null, "example.com"));
        assertFalse(ProxyNoProxyMatcher.matches(List.of(), "example.com"));
        assertFalse(ProxyNoProxyMatcher.matches(List.of(" ", ""), "example.com"));
    }

    @Test
    void exactHostIsCaseInsensitiveAndIgnoresATrailingDot() {
        assertTrue(ProxyNoProxyMatcher.matches(List.of("example.com"), "EXAMPLE.com."));
        assertFalse(ProxyNoProxyMatcher.matches(List.of("example.com"), "api.example.com"));
    }

    @Test
    void suffixFormMatchesTheBareDomainAndSubdomainsButNotLookalikes() {
        assertTrue(ProxyNoProxyMatcher.matches(List.of(".example.com"), "example.com"));
        assertTrue(ProxyNoProxyMatcher.matches(List.of(".example.com"), "api.example.com"));
        assertTrue(ProxyNoProxyMatcher.matches(List.of("*.example.com"), "deep.api.example.com"));
        assertFalse(ProxyNoProxyMatcher.matches(List.of(".example.com"), "notexample.com"));
    }

    @Test
    void wildcardMatchesEverything() {
        assertTrue(ProxyNoProxyMatcher.matches(List.of("*"), "anywhere.test"));
    }

    @Test
    void ipLiteralMatchesExactlyAndAnUnparsedCidrIsNotPretendedToMatch() {
        assertTrue(ProxyNoProxyMatcher.matches(List.of("10.0.0.7"), "10.0.0.7"));
        assertFalse(ProxyNoProxyMatcher.matches(List.of("10.0.0.0/8"), "10.1.2.3"));
    }

    @Test
    void canonicalizeTrimsDropsBlankAndDeduplicates() {
        assertEquals(List.of("a.local", "b.local"),
                ProxyNoProxyMatcher.canonicalize(
                        Arrays.asList(" a.local ", null, "", "a.local", "b.local")));
        assertEquals(List.of(), ProxyNoProxyMatcher.canonicalize(null));
    }

    @Test
    void normalizeHostSupportsNullAndBlankWithoutThrowing() {
        assertNull(ProxyNoProxyMatcher.normalizeHost(null));
        assertNull(ProxyNoProxyMatcher.normalizeHost("   "));
        assertEquals("example.com", ProxyNoProxyMatcher.normalizeHost("Example.COM."));
    }
}
