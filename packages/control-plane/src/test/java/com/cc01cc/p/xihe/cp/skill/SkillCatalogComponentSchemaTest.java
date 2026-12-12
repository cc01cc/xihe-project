package com.cc01cc.p.xihe.cp.skill;

import com.cc01cc.p.xihe.cp.config.ConfigDomainSchema;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SkillCatalogComponentSchemaTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String INSTANCE = "11111111-1111-4111-8111-111111111111";
    private static final String INSTANCE_TWO = "22222222-2222-4222-8222-222222222222";
    private static ConfigDomainSchema schema;
    @BeforeAll
    static void loadSchema() throws Exception {
        schema = new ConfigDomainSchema(MAPPER);
        schema.init();
    }
    private static String document(String componentExtra) {
        return """
                {
                  "templates": [
                    {
                      "id": "33333333-3333-4333-8333-333333333333",
                      "version": 1,
                      "name": "skill catalog template",
                      "description": "schema fixture",
                      "document": "body",
                      "components": [
                        {
                          "instanceId": "%s",
                          "type": "skill_catalog",
                          "enabled": true,
                          "config": %s
                        }
                      ]
                    }
                  ]
                }
                """.formatted(INSTANCE, componentExtra);
    }
    private static List<String> validate(String json) throws Exception {
        JsonNode node = MAPPER.readTree(json);
        return schema.validate("context-templates", node);
    }
    @Test
    void aMinimalSkillCatalogComponentPasses() throws Exception {
        assertEquals(List.of(),
                validate(document("{\"maxSkills\":40,\"includeDescriptions\":true,\"sort\":\"binding\"}")));
    }
    @Test
    void optionalMaxTokensIsAcceptedAtOneAndRefusedAtZero() throws Exception {
        assertTrue(validate(document(
                "{\"maxSkills\":40,\"includeDescriptions\":true,\"sort\":\"binding\",\"maxTokens\":1}"))
                .isEmpty());
        assertFalse(validate(document(
                "{\"maxSkills\":40,\"includeDescriptions\":true,\"sort\":\"binding\",\"maxTokens\":0}"))
                .isEmpty());
    }
    @Test
    void reservedUsageSortIsRefused() throws Exception {
        assertFalse(validate(document(
                "{\"maxSkills\":40,\"includeDescriptions\":true,\"sort\":\"usage\"}")).isEmpty());
        assertFalse(validate(document(
                "{\"maxSkills\":40,\"includeDescriptions\":true,\"sort\":\"name\"}")).isEmpty());
    }
    @Test
    void maxSkillsIsBoundedByTheDeclaredRange() throws Exception {
        assertFalse(validate(document(
                "{\"maxSkills\":0,\"includeDescriptions\":true,\"sort\":\"binding\"}")).isEmpty());
        assertFalse(validate(document(
                "{\"maxSkills\":201,\"includeDescriptions\":true,\"sort\":\"binding\"}")).isEmpty());
        assertTrue(validate(document(
                "{\"maxSkills\":200,\"includeDescriptions\":true,\"sort\":\"binding\"}")).isEmpty());
    }
    @Test
    void requiredKeysAndUnknownKeysAreEnforced() throws Exception {
        assertFalse(validate(document("{\"maxSkills\":40}")).isEmpty());
        assertFalse(validate(document(
                "{\"maxSkills\":40,\"includeDescriptions\":true,\"sort\":\"binding\",\"maxSkill\":9}"))
                .isEmpty());
    }
    @Test
    void twoSkillCatalogInstancesAreAllowed() throws Exception {
        String json = """
                {
                  "templates": [
                    {
                      "id": "33333333-3333-4333-8333-333333333333",
                      "version": 1,
                      "name": "two catalogs",
                      "description": "schema fixture",
                      "document": "body",
                      "components": [
                        {"instanceId": "%s", "type": "skill_catalog", "enabled": true,
                         "config": {"maxSkills":10,"includeDescriptions":true,"sort":"binding"}},
                        {"instanceId": "%s", "type": "skill_catalog", "enabled": false,
                         "config": {"maxSkills":40,"includeDescriptions":false,"sort":"binding"}}
                      ]
                    }
                  ]
                }
                """.formatted(INSTANCE, INSTANCE_TWO);
        assertEquals(List.of(), validate(json));
    }
}
