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

/**
 * task-384 (B+): the authority for the legal {@code {domain}} set is {@link ConfigService#DOMAINS},
 * not the {@code config-schemas/*.json} file set. Thirteen domains carry a schema; the fourteenth
 * ({@code model-config}) is carried whole by {@code ApiRequestTemplateService}, which
 * {@link ConfigService#putLayerInternal} forwards to before any schema validation could run.
 *
 * <p>This gate pins both halves of that statement:
 * <ul>
 *   <li>every registered domain owns a schema file, and no orphan schema file exists;</li>
 *   <li>the template keys cannot be cleared through the generic path and must carry the declared
 *       {@code constraint.locked=clear} that the dedicated delete guard consumes.</li>
 * </ul>
 *
 * <p>task-1988: the class runs on the PostgreSQL integration lane. The H2 lane only seeded three
 * {@code config_keys} rows, so it could not prove that the Flyway declarations carry the
 * template-key clear guard; a migrated template database is the only lane where that assertion
 * has its real premise.
 */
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
        // task-1411 批 B：model-config 并进 model-config 后带上 schema，
        // 「唯一无 schema 的域」这个例外消失 —— 断言从「恰好一个例外」改成「一个都不许有」。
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
            // task-1411 批 B：转发从「按域」改成「按 key」—— 模板三键仍归 ApiRequestTemplateService，
            // 所以整行清 templates 必须拿模板服务自己的 409（published 修订不可抹）。
            CpApiException rejected = assertThrows(CpApiException.class,
                    () -> configService.deleteKey("instance", "model-config", "templates",
                            "probe", null, null));
            assertEquals("API_REQUEST_TEMPLATE_REVISION_IMMUTABLE", rejected.getCode(),
                    "model-config.templates must still be guarded by the template service");
            // The declaration itself, not the message wording, is the stable contract: the registry
            // carries constraint.locked and deleteKeyInternal maps it to the dedicated error code.
            String declaredReason = ConfigPolicy.blockedClearReason("model-config", "templates");
            assertNotNull(declaredReason,
                    "model-config.templates must declare a clear lock in config_keys");
            assertEquals("clear", declaredReason,
                    "the declaration must carry the clear guard that the delete path consumes");

            // 同域的非模板键不受这条守卫影响（证明判据是 key 级，不是域级）。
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
