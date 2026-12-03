package com.cc01cc.p.xihe.cp.provider;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ProviderCapabilityProfileTest {

    @Test
    void catalogCapabilitiesSelectNamedProfile() {
        ProviderCatalogService catalog = mock(ProviderCatalogService.class);
        ObjectNode definition = new ObjectMapper().createObjectNode();
        definition.putObject("supports").put("streaming", true);
        when(catalog.require("vendor")).thenReturn(definition);
        when(catalog.toolsSupported("vendor", "openai-chat-completions", 1)).thenReturn(true);
        when(catalog.visionSupported("vendor", "openai-chat-completions", 1)).thenReturn(true);

        ProviderCapabilityProfile profile = ProviderCapabilityProfile.resolve(
                catalog, "vendor", "openai-chat-completions", 1, null);

        assertEquals("openai-chat-tools", profile.id());
        assertTrue(profile.tools());
        assertTrue(profile.vision());
        assertTrue(profile.streaming());
        assertTrue(profile.evidence().contains("provider-catalog"));
    }

    @Test
    void missingCatalogCapabilityFailsClosed() {
        ProviderCatalogService catalog = mock(ProviderCatalogService.class);
        ObjectNode definition = new ObjectMapper().createObjectNode();
        when(catalog.require("vendor")).thenReturn(definition);

        ProviderCapabilityProfile profile = ProviderCapabilityProfile.resolve(
                catalog, "vendor", "openai-chat-completions", 1, null);

        assertEquals("openai-chat-basic", profile.id());
        assertFalse(profile.tools());
        assertFalse(profile.vision());
        assertFalse(profile.streaming());
    }

    @Test
    void connectionOverrideRequiresEvidenceAndUsesNativeChatShape() {
        ProviderCatalogService catalog = mock(ProviderCatalogService.class);
        ObjectNode definition = new ObjectMapper().createObjectNode();
        when(catalog.require("vendor")).thenReturn(definition);
        ProviderCapabilityProfile profile = ProviderCapabilityProfile.resolve(
                catalog, "vendor", "openai-chat-completions", 1, null);

        assertThrows(IllegalArgumentException.class,
                () -> profile.withOverride(
                        new ProviderCapabilityProfile.ExplicitOverride(
                                null, true, null, "")));

        ProviderCapabilityProfile overridden = profile.withOverride(
                new ProviderCapabilityProfile.ExplicitOverride(
                        null, true, null, "verified by provider probe"));
        assertEquals("openai-chat-tools+connection-override", overridden.id());
        assertTrue(overridden.tools());

        ProviderCapabilityProfile embedding = ProviderCapabilityProfile.resolve(
                catalog, "vendor", "openai-embeddings", 1, null);
        assertThrows(IllegalArgumentException.class,
                () -> embedding.withOverride(
                        new ProviderCapabilityProfile.ExplicitOverride(
                                null, true, null, "invalid widening")));
    }
}
