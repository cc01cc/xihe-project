package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import java.io.IOException;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConfigDomainSchemaCoverageTest extends AbstractIntegrationTest {
    @Autowired
    private ConfigService configService;
    @Autowired
    private ObjectMapper objectMapper;
    @Test
    void everyDomainHasExactlyOneSchemaFile() throws IOException {
        Set<String> schemaDomains = schemaFileDomains();
        assertTrue(ConfigService.DOMAINS.containsAll(schemaDomains),
                "every schema file must belong to a registered domain; orphans: " + difference(schemaDomains,
                        ConfigService.DOMAINS));
        Set<String> withoutSchema = difference(ConfigService.DOMAINS, schemaDomains);
        assertEquals(Set.of(), withoutSchema,
                "every domain must carry a schema after the task-1411 merge; a schema-less domain "
                        + "would let the generic path accept arbitrary keys");
    }
    @Test
    void agentConfigSchemaDoesNotPublishRetiredTemplateKeys() throws IOException {
        try (var input = new ClassPathResource("config-schemas/agent-config.json").getInputStream()) {
            JsonNode schema = objectMapper.readTree(input);
            JsonNode properties = schema.path("properties");
            assertFalse(properties.has("presets"), "agent-config.presets is retired");
            assertFalse(properties.has("templates"), "agent-config.templates is retired");
            JsonNode definitions = schema.path("$defs");
            assertTrue(definitions.isMissingNode() || definitions.isEmpty(),
                    "the template-only $defs block must not survive: " + definitions);
        }
    }
    @Test
    void theTemplateKeysStillRouteThroughTheDedicatedService() {
        UUID user = UUID.randomUUID();
        TenantContext.setUserId(user.toString());
        try {
            CpApiException rejected = assertThrows(CpApiException.class,
                    () -> configService.deleteKey("instance", "model-config", "templates",
                            "probe", null, null));
            assertEquals("API_REQUEST_TEMPLATE_REVISION_IMMUTABLE", rejected.getCode(),
                    "model-config.templates must still be guarded by the template service");
            String declaredReason = ConfigPolicy.blockedClearReason("model-config", "templates");
            assertNotNull(declaredReason,
                    "model-config.templates must declare a clear lock in config_keys");
            assertEquals("clear", declaredReason,
                    "the declaration must carry the clear guard that the delete path consumes");
            assertNotNull(configService.deleteKey("instance", "model-config", "profile",
                    "probe", null, null));
        } finally {
            TenantContext.clear();
        }
    }
    private static Set<String> difference(Set<String> left, Set<String> right) {
        Set<String> result = new TreeSet<>(left);
        result.removeAll(right);
        return result;
    }
    private static Set<String> schemaFileDomains() throws IOException {
        PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();
        Set<String> domains = new TreeSet<>();
        for (Resource resource : resolver.getResources("classpath:config-schemas/*.json")) {
            String filename = resource.getFilename();
            assertNotNull(filename, "schema resource without a filename");
            domains.add(filename.replace(".json", ""));
        }
        return domains;
    }
}
