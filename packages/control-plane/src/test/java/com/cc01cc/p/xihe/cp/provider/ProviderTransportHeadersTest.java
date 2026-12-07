package com.cc01cc.p.xihe.cp.provider;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ProviderTransportHeadersTest {

    @Test
    void bearerIsInjectedOnlyByTheTrustedBuilder() {
        Map<String, String> headers = ProviderTransportHeaders.withBearer(
                ProviderTransportHeaders.acceptJson(), "sk-test");

        assertEquals("Bearer sk-test", headers.get("Authorization"));
        assertFalse(headers.isEmpty());
    }

    @Test
    void connectionHeadersCannotOwnAuthentication() {
        assertThrows(IllegalArgumentException.class,
                () -> ProviderTransportHeaders.withCustom(
                        ProviderTransportHeaders.acceptJson(),
                        Map.of("Authorization", "Bearer attacker")));
        assertThrows(IllegalArgumentException.class,
                () -> ProviderTransportHeaders.withCustom(
                        ProviderTransportHeaders.acceptJson(),
                        Map.of("X-Api-Key", "secret")));
    }

    @Test
    void proxyAuthorizationRemainsReservedInEveryCase() {
        assertThrows(IllegalArgumentException.class,
                () -> ProviderTransportHeaders.withCustom(
                        ProviderTransportHeaders.acceptJson(),
                        Map.of("Proxy-Authorization", "Basic attacker")));
        assertThrows(IllegalArgumentException.class,
                () -> ProviderTransportHeaders.withCustom(
                        ProviderTransportHeaders.acceptJson(),
                        Map.of("proxy-authorization", "Basic attacker")));
    }

    @Test
    void nonSensitiveStaticHeadersAreAllowed() {
        Map<String, String> headers = ProviderTransportHeaders.withCustom(
                ProviderTransportHeaders.acceptJson(),
                Map.of("HTTP-Referer", "https://xihe.local", "X-Title", "Xihe"));

        assertEquals("https://xihe.local", headers.get("HTTP-Referer"));
        assertEquals("Xihe", headers.get("X-Title"));
    }

    @Test
    void headerValuesRejectLineBreaks() {
        assertThrows(IllegalArgumentException.class,
                () -> ProviderTransportHeaders.withCustom(
                        ProviderTransportHeaders.acceptJson(),
                        Map.of("X-Title", "safe\r\nInjected: true")));
        assertThrows(IllegalArgumentException.class,
                () -> ProviderTransportHeaders.withBearer(
                        ProviderTransportHeaders.acceptJson(), "secret\r\nInjected: true"));
    }
}
