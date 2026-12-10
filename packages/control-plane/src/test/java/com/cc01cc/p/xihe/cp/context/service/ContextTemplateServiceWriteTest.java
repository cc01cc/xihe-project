package com.cc01cc.p.xihe.cp.context.service;


import com.cc01cc.p.xihe.cp.config.ConfigDomainSchema;
import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The append-only rules the context-template write routes delegate to. */
class ContextTemplateServiceWriteTest {

    private static final UUID USER = UUID.randomUUID();
    private static final String DOMAIN = ContextTemplateService.DOMAIN;

    private final ObjectMapper json = new ObjectMapper();
    private final Map<String, String> store = new HashMap<>();
    private ContextTemplateService service;

    @BeforeEach
    void setUp() {
        ConfigService config = mock(ConfigService.class);
        when(config.layerEntries(anyString(), eq(DOMAIN), any(), any()))
                .thenAnswer(invocation -> new HashMap<>(store));
        doAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            Map<String, String> entries = invocation.getArgument(2);
            store.clear();
            store.putAll(entries);
            return null;
        }).when(config).putLayer(anyString(), eq(DOMAIN), any(), anyString(), any(), any());
        doAnswer(invocation -> null).when(config).deleteKey(anyString(), eq(DOMAIN), anyString(),
                anyString(), any(), any());
        ConfigDomainSchema schema = mock(ConfigDomainSchema.class);
        when(schema.validate(eq(DOMAIN), any())).thenReturn(List.of());
        service = new ContextTemplateService(config, schema, json);
    }

    @Test
    void putLayer_acceptsContiguousAppend() {
        UUID id = UUID.randomUUID();
        service.putLayer("user", Map.of("templates", array(revision(id, 1)).toString()),
                "actor", USER, null);
        service.putLayer("user", Map.of("templates",
                        array(revision(id, 1), revision(id, 2)).toString()),
                "actor", USER, null);

        ArrayNode persisted = (ArrayNode) json.readTree(store.get("templates"));
        assertEquals(2, persisted.size());
        assertEquals(2, persisted.get(1).path("version").asInt());
    }

    @Test
    void putLayer_rejectsPublishedRevisionChange() {
        UUID id = UUID.randomUUID();
        service.putLayer("user", Map.of("templates", array(revision(id, 1)).toString()),
                "actor", USER, null);
        ObjectNode changed = revision(id, 1);
        changed.put("name", "changed");

        CpApiException error = assertThrows(CpApiException.class, () -> service.putLayer(
                "user", Map.of("templates", array(changed).toString()), "actor", USER, null));

        assertEquals("CONTEXT_TEMPLATE_REVISION_IMMUTABLE", error.getCode());
    }

    @Test
    void putLayer_rejectsSkippedRevision() {
        UUID id = UUID.randomUUID();
        service.putLayer("user", Map.of("templates", array(revision(id, 1)).toString()),
                "actor", USER, null);

        CpApiException error = assertThrows(CpApiException.class, () -> service.putLayer(
                "user", Map.of("templates",
                        array(revision(id, 1), revision(id, 3)).toString()),
                "actor", USER, null));

        assertEquals("INVALID_CONTEXT_TEMPLATE", error.getCode());
    }

    private ArrayNode array(ObjectNode... revisions) {
        ArrayNode array = json.createArrayNode();
        for (ObjectNode revision : revisions) {
            array.add(revision);
        }
        return array;
    }

    private ObjectNode revision(UUID id, int version) {
        ObjectNode revision = json.createObjectNode();
        revision.put("id", id.toString());
        revision.put("version", version);
        revision.put("name", "Custom " + version);
        revision.put("description", "");
        revision.put("document", "hello");
        revision.set("components", json.createArrayNode());
        return revision;
    }
}
