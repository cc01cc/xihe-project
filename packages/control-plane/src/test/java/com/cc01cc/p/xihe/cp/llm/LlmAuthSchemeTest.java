package com.cc01cc.p.xihe.cp.llm;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1201: the three header families must match the Agent's {@code api_sender.py:577-585}, and an
 * unknown scheme must fail closed instead of dispatching unauthenticated.
 */
class LlmAuthSchemeTest {

    @Test
    void bearerCarriesAuthorizationHeader() {
        Map<String, String> headers = LlmAuthScheme.BEARER.headers("sk-1");
        assertEquals("Bearer sk-1", headers.get("Authorization"));
        assertEquals(1, headers.size());
    }

    @Test
    void apiKeyCarriesBareApiKeyHeader() {
        Map<String, String> headers = LlmAuthScheme.API_KEY.headers("sk-1");
        assertEquals("sk-1", headers.get("api-key"));
        assertFalse(headers.containsKey("Authorization"));
    }

    @Test
    void anthropicCarriesKeyAndVersion() {
        Map<String, String> headers = LlmAuthScheme.ANTHROPIC.headers("sk-1");
        assertEquals("sk-1", headers.get("x-api-key"));
        assertEquals("2023-06-01", headers.get("anthropic-version"));
    }

    @Test
    void nullKeyEmitsNoSecretButKeepsStaticCompanion() {
        assertTrue(LlmAuthScheme.BEARER.headers(null).isEmpty());
        assertTrue(LlmAuthScheme.API_KEY.headers(null).isEmpty());
        Map<String, String> anthropic = LlmAuthScheme.ANTHROPIC.headers(null);
        assertEquals("2023-06-01", anthropic.get("anthropic-version"));
        assertFalse(anthropic.containsKey("x-api-key"));
    }

    @Test
    void parseRoundTripsRegistryTokens() {
        assertEquals(LlmAuthScheme.BEARER, LlmAuthScheme.parse("bearer"));
        assertEquals(LlmAuthScheme.API_KEY, LlmAuthScheme.parse("api-key"));
        assertEquals(LlmAuthScheme.ANTHROPIC, LlmAuthScheme.parse("anthropic"));
        assertEquals("bearer", LlmAuthScheme.BEARER.token());
        assertEquals("api-key", LlmAuthScheme.API_KEY.token());
        assertEquals("anthropic", LlmAuthScheme.ANTHROPIC.token());
    }

    @Test
    void unknownOrMissingSchemeFailsClosed() {
        assertThrows(IllegalArgumentException.class, () -> LlmAuthScheme.parse(null));
        assertThrows(IllegalArgumentException.class, () -> LlmAuthScheme.parse(""));
        assertThrows(IllegalArgumentException.class, () -> LlmAuthScheme.parse("none"));
    }
}
