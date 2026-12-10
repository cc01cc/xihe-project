package com.cc01cc.p.xihe.cp.workspace.service;

import com.cc01cc.p.xihe.cp.config.ConfigDomainSchema;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * task-2231: {@code tool_definitions} was a config-domain type with no producer, no render path and
 * no production caller of the component builder. It is retired from the schema; this negative
 * assertion keeps it retired, so a future re-add must bring a real source with it.
 */
class ContextTemplateComponentSchemaTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String INSTANCE = "11111111-1111-4111-8111-111111111111";

    private static ConfigDomainSchema schema;

    @BeforeAll
    static void loadSchema() throws Exception {
        schema = new ConfigDomainSchema(MAPPER);
        schema.init();
    }

    private static String document(String component) {
        return """
                {
                  "templates": [
                    {
                      "id": "33333333-3333-4333-8333-333333333333",
                      "version": 1,
                      "name": "component type template",
                      "description": "schema fixture",
                      "document": "body",
                      "components": [%s]
                    }
                  ]
                }
                """.formatted(component);
    }

    private static String component(String type, String config) {
        return """
                {"instanceId": "%s", "type": "%s", "enabled": true, "config": %s}
                """.formatted(INSTANCE, type, config);
    }

    private static List<String> validate(String json) throws Exception {
        JsonNode node = MAPPER.readTree(json);
        return schema.validate("context-templates", node);
    }

    @Test
    void aLiveComponentTypeStillPasses() throws Exception {
        assertEquals(List.of(), validate(document(
                component("system_prompt", "{\"source\":\"system\",\"includeAgentPrompt\":true}"))));
    }

    @Test
    void retiredToolDefinitionsTypeIsRefused() throws Exception {
        String retired = component("tool_definitions",
                "{\"selection\":\"all_authorized\",\"includeDescriptions\":true,"
                        + "\"includeSchemas\":true,\"maxTools\":5,\"maxTokens\":200}");
        assertFalse(validate(document(retired)).isEmpty());
    }
}
