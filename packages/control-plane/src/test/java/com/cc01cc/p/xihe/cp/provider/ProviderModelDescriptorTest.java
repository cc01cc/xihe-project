package com.cc01cc.p.xihe.cp.provider;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

class ProviderModelDescriptorTest {

    @Test
    void remoteMetadataIsNormalizedWithoutNameBasedCapabilityInference() throws Exception {
        JsonNode item = new ObjectMapper().readTree("""
                {
                  "id": "vendor-chat",
                  "display_name": "Vendor Chat",
                  "context_length": 131072,
                  "max_completion_tokens": 8192,
                  "reasoning": true,
                  "input_modalities": ["text", "image"]
                }
                """);

        ProviderModelDescriptor descriptor = ProviderModelDescriptor.remote(item);

        assertEquals("vendor-chat", descriptor.id());
        assertEquals("Vendor Chat", descriptor.displayName());
        assertEquals(131072L, descriptor.contextWindow());
        assertEquals(8192L, descriptor.maxOutputTokens());
        assertEquals(true, descriptor.reasoning());
        assertEquals(java.util.List.of("text", "image"), descriptor.modalities());
        assertFalse(descriptor.modalities().isEmpty());
    }

    @Test
    void manualModelsHaveIdentityOnly() {
        ProviderModelDescriptor descriptor = ProviderModelDescriptor.manual("local-model");

        assertEquals("local-model", descriptor.id());
        assertEquals("local-model", descriptor.displayName());
        assertNull(descriptor.contextWindow());
        assertEquals(java.util.List.of(), descriptor.modalities());
    }
}
