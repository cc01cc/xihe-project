package com.cc01cc.p.xihe.cp.config;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import com.cc01cc.p.xihe.cp.config.entity.ConfigEntity;
import com.cc01cc.p.xihe.cp.config.repository.ConfigAuditRepository;
import com.cc01cc.p.xihe.cp.config.repository.ConfigJpaRepository;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Service-level semantics of the shared layer — the five-hop
 * priority, whole-unit (EXPLICIT_ONLY) semantics, the domain guard, and the
 * same-fixture agreement between the llm and embedding profile chains.
 */
@SpringBootTest
@ActiveProfiles("h2")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ConfigWorkspaceDefaultProfileTest {

    @Autowired
    private ConfigService configService;

    @Autowired
    private EmbeddingProfileService embeddingProfiles;

    @Autowired
    private ConfigJpaRepository repo;

    @Autowired
    private ConfigAuditRepository auditRepo;

    private final UUID userA = UUID.randomUUID();
    private final UUID wsA = UUID.randomUUID();

    @BeforeEach
    void cleanDb() {
        auditRepo.deleteAll();
        repo.deleteAll();
    }

    private ConfigEntity row(String layer, String domain, String key, String value, UUID userId) {
        ConfigEntity entity = new ConfigEntity();
        entity.setLayer(layer);
        entity.setDomain(domain);
        entity.setConfigKey(key);
        entity.setConfigValue(value);
        entity.setUserId(userId);
        entity.setUpdatedBy("test");
        return entity;
    }

    @Test
    void fiveHopPriority_defaultBeatsUserAndInstanceLosesToWorkspace() {
        // The model domains are not writable at either workspace-scoped layer, so the five-hop
        // chain is pinned on agent-config (writable at instance / user /
        // workspace-default / workspace alike).
        configService.putLayer("instance", "agent-config",
            Map.of("runMaxTurns", "10"), "admin", null, null);
        configService.putLayer("user", "agent-config",
            Map.of("runMaxTurns", "20"), "user", userA, null);
        configService.putLayer("workspace-default", "agent-config",
            Map.of("runMaxTurns", "30"), "admin", null, null);

        // default beats the user row ...
        assertEquals("30", configService.resolve("agent-config", "runMaxTurns", userA, null));
        // ... and the instance row.
        assertEquals("30", configService.resolve("agent-config", "runMaxTurns", null, null));

        // ... and loses whole to an explicit workspace row.
        configService.putLayer("workspace", "agent-config",
            Map.of("runMaxTurns", "40"), "user", null, wsA);
        assertEquals("40", configService.resolve("agent-config", "runMaxTurns", userA, wsA));

        // effective source follows the same hop.
        assertEquals("workspace",
            configService.effective("agent-config", userA, wsA).source());
        assertEquals("workspace-default",
            configService.effective("agent-config", userA, null).source());

        // clearing the default falls back to user, then instance.
        configService.deleteKey("workspace-default", "agent-config", "runMaxTurns",
            "admin", null, null);
        assertEquals("20", configService.resolve("agent-config", "runMaxTurns", userA, null));
        assertEquals("10", configService.resolve("agent-config", "runMaxTurns", null, null));
    }

    @Test
    void domainGuard_nonWritableDomainsAnswer400() {
        CpApiException logging = assertThrows(CpApiException.class, () ->
            configService.putLayer("workspace-default", "logging",
                Map.of("logLevel", "DEBUG"), "admin", null, null));
        assertEquals("DOMAIN_NOT_WORKSPACE_WRITABLE", logging.getCode());

        CpApiException templates = assertThrows(CpApiException.class, () ->
            configService.putLayer("workspace-default", "model-config",
                Map.of("connectionDefaultTemplates", "{}"), "admin", null, null));
        assertEquals("DOMAIN_NOT_WORKSPACE_WRITABLE", templates.getCode());

        // one of the four behavior domains is writable and resolves for any consumer.
        configService.putLayer("workspace-default", "job-policy",
            Map.of("defaultTimeoutSecs", "60"), "admin", null, null);
        assertEquals("60", configService.resolve("job-policy", "defaultTimeoutSecs", userA, wsA));
    }

    @Test
    void workspaceDefaultWritableSet_includesContextTemplatesButExcludesModelDomains() {
        // The model domains are not writable at BOTH workspace-scoped layers.
        // context-templates is an inheritable whole unit.
        for (String domain : java.util.List.of("agent-config", "approval-policy", "job-policy")) {
            assertTrue(ConfigService.isLayerWritable("workspace-default", domain), domain);
        }
        for (String domain : java.util.List.of("model-config", "embedding", "rag")) {
            assertFalse(ConfigService.isLayerWritable("workspace-default", domain), domain);
        }
        assertTrue(ConfigService.isLayerWritable("workspace-default", "context-templates"));
        assertFalse(ConfigService.isLayerWritable("workspace-default", "model-config"));
        assertFalse(ConfigService.isLayerWritable("workspace-default", "pricing"));

        // The per-workspace layer holds the four behavior domains plus the service-only
        // context-templates; the model 4 domains are gone here too.
        assertTrue(ConfigService.isLayerWritable("workspace", "context-templates"));
        // api-request-templates merged into model-config, so the workspace layer cannot write
        // model-config as a whole (the model domains stay refused); only the three template keys
        // are exempt, per key (see isTemplateOnlyWrite).
        assertFalse(ConfigService.isLayerWritable("workspace", "model-config"));
        for (String domain : java.util.List.of("agent-config", "approval-policy", "job-policy")) {
            assertTrue(ConfigService.isLayerWritable("workspace", domain), domain);
        }
        for (String domain : java.util.List.of("model-config", "embedding", "rag")) {
            assertFalse(ConfigService.isLayerWritable("workspace", domain), domain);
        }
    }

    @Test
    void explicitOnlyEmbedding_wholeUnitWriteAndClear() {
        // embedding is not writable at the workspace layers; the whole-unit write/clear mechanic is
        // pinned on the user layer, where embedding stays writable.
        String profile = "{\"providerId\":\"dashscope\",\"connectionKey\":\"emb\","
            + "\"model\":\"" + EmbeddingProfileService.FIXED_MODEL + "\"}";
        configService.putLayer("user", "embedding",
            Map.of("profile", profile), "admin", userA, null);
        assertEquals(profile, configService.layerEntries("user", "embedding", userA, null)
            .get("profile"));

        // partial unit fails closed (schema/unit validation rejects it; the
        // controller maps this family to 400 INVALID_REQUEST).
        assertThrows(IllegalArgumentException.class, () ->
            configService.putLayer("user", "embedding",
                Map.of("profile", "{\"providerId\":\"dashscope\"}"), "admin", userA, null));

        // an empty body clears the whole layer row so the layer inherits again
        // (same whole-unit clear semantics as every other layer).
        configService.putLayer("user", "embedding",
            Map.of(), "admin", userA, null);
        assertNull(configService.layerEntries("user", "embedding", userA, null)
            .get("profile"));
    }

    @Test
    void llmAndEmbeddingChains_agreeOnTheSameFixture() {
        String embeddingProfile = "{\"providerId\":\"p\",\"connectionKey\":\"k\","
            + "\"model\":\"" + EmbeddingProfileService.FIXED_MODEL + "\"}";
        // Same fixture: only a workspace-default profile in each chain.
        repo.save(row("workspace-default", "model-config", "profile",
            "{\"providerId\":\"p\",\"connectionKey\":\"k\",\"model\":\"m\"}", null));
        repo.save(row("workspace-default", "embedding", "profile", embeddingProfile, null));

        String llmScope = configService.effectiveLlmProfile(userA, wsA).profileScope();
        String embeddingScope = embeddingProfiles.effectiveProfile(userA, wsA).profileScope();
        assertEquals("workspace-default", llmScope);
        assertEquals(llmScope, embeddingScope);

        // The shared workspace default outranks the user layer in both chains.
        repo.save(row("user", "model-config", "profile",
            "{\"providerId\":\"p\",\"connectionKey\":\"k\",\"model\":\"m\"}", userA));
        repo.save(row("user", "embedding", "profile", embeddingProfile, userA));
        assertEquals("workspace-default", configService.effectiveLlmProfile(userA, wsA).profileScope());
        assertEquals("workspace-default", embeddingProfiles.effectiveProfile(userA, wsA).profileScope());

        // Clearing the shared default lets the user layer supply both chains.
        repo.findByLayerAndDomainAndConfigKey("workspace-default", "model-config", "profile")
            .ifPresent(repo::delete);
        repo.findByLayerAndDomainAndConfigKey("workspace-default", "embedding", "profile")
            .ifPresent(repo::delete);
        assertEquals("user", configService.effectiveLlmProfile(userA, wsA).profileScope());
        assertEquals("user", embeddingProfiles.effectiveProfile(userA, wsA).profileScope());
    }
}
