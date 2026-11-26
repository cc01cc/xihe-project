package com.cc01cc.p.xihe.cp.provider;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ApiInputTypeServiceTest {

    private final ApiInputTypeService service = new ApiInputTypeService(new ObjectMapper());

    @Test
    void loadsBuiltInTargetTypes() {
        // No hard-coded total: the constructor already rejects duplicate id/version entries,
        // so the registry size is validated structurally, not by a magic number.
        assertEquals("chat", service.operation("openai-chat-completions", 1));
        assertEquals("chat", service.operation("anthropic-messages", 1));
        assertEquals("chat", service.operation("openai-responses", 1));
        assertEquals("embedding", service.operation("dashscope-multimodal-embedding", 1));
        assertTrue(service.contains("openai-chat-completions", 1));
        // task-1199: the Responses wire shape is declared once, under its new id.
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
