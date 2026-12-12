package com.cc01cc.p.xihe.cp.provider;

import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ApiInputTypeServiceTest {
    private final ApiInputTypeService service = new ApiInputTypeService(new ObjectMapper());
    @Test
    void loadsBuiltInTargetTypes() {
        assertEquals("chat", service.operation("openai-chat-completions", 1));
        assertEquals("chat", service.operation("anthropic-messages", 1));
        assertEquals("chat", service.operation("openai-responses", 1));
        assertEquals("embedding", service.operation("dashscope-multimodal-embedding", 1));
        assertTrue(service.contains("openai-chat-completions", 1));
        assertEquals("responses", service.shape("openai-responses", 1));
        assertEquals("/responses", service.require("openai-responses", 1).get("path"));
    }
    @Test
    void removedAndRenamedIdsAreNoLongerRegistryEntries() {
        assertThrows(IllegalArgumentException.class, () -> service.require("legacy-responses-id", 1));
        assertThrows(IllegalArgumentException.class, () -> service.require("dashscope-generation", 1));
    }
    @Test
    void rejectsUnknownType() {
        assertThrows(IllegalArgumentException.class, () -> service.require("not-a-type", 1));
    }
    @Test
    void registryDefinitionsCannotBeMutatedThroughReads() {
        assertThrows(UnsupportedOperationException.class,
                () -> service.list().clear());
        assertThrows(UnsupportedOperationException.class,
                () -> service.require("openai-chat-completions", 1).put("operation", "embedding"));
        assertThrows(UnsupportedOperationException.class,
                () -> service.find("openai-chat-completions", 1).orElseThrow().put("version", 2));
        assertEquals("chat", service.operation("openai-chat-completions", 1));
    }
}
