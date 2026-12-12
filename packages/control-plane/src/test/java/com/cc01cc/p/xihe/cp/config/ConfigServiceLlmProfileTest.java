package com.cc01cc.p.xihe.cp.config;

import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConfigServiceLlmProfileTest extends ConfigServiceTestBase {
    @Test
    void putLayer_llmProfileRejectsPartialProfile() {
        IllegalArgumentException schemaError = assertThrows(IllegalArgumentException.class, () ->
            configService.putLayer("instance", "model-config",
                Map.of("profile", "{\"providerId\":\"deepseek\"}"), "admin", null, null));
        assertTrue(schemaError.getMessage().contains("complete providerId/connectionKey/model unit"),
            schemaError.getMessage());
        CpApiException parseError = assertThrows(CpApiException.class, () ->
            configService.putLayer("instance", "model-config",
                Map.of("profile",
                    "{\"providerId\":\"\",\"connectionKey\":\"default\",\"model\":\"m\"}"),
                "admin", null, null));
        assertEquals("INVALID_REQUEST", parseError.getCode());
        assertTrue(parseError.getMessage().contains("complete providerId/connectionKey/model unit"));
    }

    @Test
    void putLayer_llmProfileRejectsExtraFields() {
        assertThrows(IllegalArgumentException.class, () ->
            configService.putLayer("instance", "model-config",
                Map.of("profile",
                    "{\"providerId\":\"deepseek\",\"connectionKey\":\"default\",\"model\":\"m\",\"extra\":\"x\"}"),
                "admin", null, null));
    }

    @Test
    void putLayer_llmProfileUserLayerRejectedWithoutReadyConnection() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () ->
            configService.putLayer("user", "model-config",
                Map.of("profile", profile("deepseek", "default", "deepseek-chat")),
                "user", userA, null));
        assertTrue(error.getMessage().contains(
            "No ready provider connection for profile: deepseek/default"));
    }

    @Test
    void putLayer_llmProfileUserLayerRejectedWhenConnectionNotReady() {
        saveConnection("USER", userA.toString(), "deepseek", true, "VERIFYING");
        saveConnection("USER", userA.toString(), "openai", false, "READY");
        assertThrows(IllegalArgumentException.class, () ->
            configService.putLayer("user", "model-config",
                Map.of("profile", profile("deepseek", "default", "deepseek-chat")),
                "user", userA, null));
        assertThrows(IllegalArgumentException.class, () ->
            configService.putLayer("user", "model-config",
                Map.of("profile", profile("openai", "default", "gpt-4o")),
                "user", userA, null));
    }

    @Test
    void putLayer_llmProfileUserLayerRejectedWhenProviderMismatch() {
        saveConnection("USER", userA.toString(), "openai", "default", true, "READY");
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () ->
            configService.putLayer("user", "model-config",
                Map.of("profile", profile("deepseek", "default", "deepseek-chat")),
                "user", userA, null));
        assertTrue(error.getMessage().contains(
            "No ready provider connection for profile: deepseek/default"));
    }

    @Test
    void putLayer_llmProfileUserLayerAcceptedWithReadyUserConnection() {
        saveConnection("USER", userA.toString(), "deepseek", true, "READY");
        configService.putLayer("user", "model-config",
            Map.of("profile", profile("deepseek", "default", "deepseek-chat")),
            "user", userA, null);
        assertEquals(profile("deepseek", "default", "deepseek-chat"),
            configService.layerEntries("user", "model-config", userA, null).get("profile"));
    }

    @Test
    void putLayer_llmProfileWorkspaceLayerVerdictPrecedesReadyWorkspaceConnection() {
        saveConnection("WORKSPACE", wsA.toString(), "xiaomi", "default", true, "READY");
        ConfigService.ConfigAccessException refused =
                assertThrows(ConfigService.ConfigAccessException.class, () ->
            configService.putLayer("workspace", "model-config",
                Map.of("profile", profile("xiaomi", "default", "mimo-v2.5")),
                "user", userA, wsA));
        assertTrue(refused.getMessage().contains("not writable at the workspace layer"));
    }

    @Test
    void putLayer_llmProfileInstanceStaysContextFree() {
        configService.putLayer("instance", "model-config",
            Map.of("profile", profile("deepseek", "default", "deepseek-chat")),
            "admin", null, null);
        assertEquals(profile("deepseek", "default", "deepseek-chat"),
            configService.layerEntries("instance", "model-config", null, null).get("profile"));
    }

    @Test
    void putLayer_llmProfileEmptyValueClearsLayerToInherit() {
        saveConnection("USER", userA.toString(), "openai", true, "READY");
        configService.putLayer("instance", "model-config",
            Map.of("profile", profile("deepseek", "default", "deepseek-chat")),
            "admin", null, null);
        configService.putLayer("user", "model-config",
            Map.of("profile", profile("openai", "default", "gpt-4o")),
            "user", userA, null);
        configService.putLayer("user", "model-config", Map.of("profile", ""), "user", userA, null);
        assertTrue(configService.layerEntries("user", "model-config", userA, null).isEmpty(),
            "an empty profile PUT must remove the layer row so the layer inherits again");
        ConfigService.EffectiveLlmProfile effective =
            configService.effectiveLlmProfile(userA, null);
        assertEquals("deepseek", effective.profile().providerId());
        assertEquals("instance", effective.profileScope());
    }

    @Test
    void putLayer_llmLegacyKeysRejectedBySchema() {
        for (String legacy : List.of("defaultProvider", "defaultModel", "openaiModel",
                "openaiApiBase", "baseUrl", "xiaomiModel", "xiaomiApiBase")) {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () ->
                configService.putLayer("instance", "model-config",
                    Map.of(legacy, "value"), "admin", null, null),
                "legacy key must be rejected: " + legacy);
            assertTrue(error.getMessage().contains("key is not declared in config_keys"),
                "legacy key must be refused by the declaration table: " + legacy
                    + " / " + error.getMessage());
        }
    }

    @Test
    void effectiveLlmProfile_userWinsThenInstance_workspaceLayerGone() {
        saveConnection("USER", userA.toString(), "openai", true, "READY");
        configService.putLayer("instance", "model-config",
            Map.of("profile", profile("deepseek", "default", "instance-model")),
            "admin", null, null);
        configService.putLayer("user", "model-config",
            Map.of("profile", profile("openai", "default", "user-model")),
            "user", userA, null);
        ConfigService.EffectiveLlmProfile effective =
            configService.effectiveLlmProfile(userA, wsA);
        assertEquals("openai", effective.profile().providerId());
        assertEquals("user", effective.profileScope());
        effective = configService.effectiveLlmProfile(userA, null);
        assertEquals("openai", effective.profile().providerId());
        assertEquals("user", effective.profileScope());
        effective = configService.effectiveLlmProfile(null, null);
        assertEquals("deepseek", effective.profile().providerId());
        assertEquals("instance", effective.profileScope());
        effective = configService.effectiveLlmProfile(userB, null);
        assertEquals("deepseek", effective.profile().providerId());
    }

    @Test
    void effectiveLlmProfile_noProfileAnywhereIsExplicitlyEmpty() {
        ConfigService.EffectiveLlmProfile effective =
            configService.effectiveLlmProfile(userA, wsA);
        assertNull(effective.profile());
        assertNull(effective.profileScope());
    }

    @Test
    void resolveLlmProfile_userProfileUsesOnlyUserConnection() {
        saveConnection("USER", userA.toString(), "deepseek", "default", true, "READY");
        saveConnection("WORKSPACE", wsA.toString(), "deepseek", "default", true, "READY");
        configService.putLayer("user", "model-config",
            Map.of("profile", profile("deepseek", "default", "deepseek-chat")),
            "user", userA, null);
        ConfigService.ResolvedLlmProfile resolved =
            configService.resolveLlmProfile(userA, wsA);
        assertEquals("USER", resolved.connectionOwnerType());
        assertEquals(userA.toString(), resolved.connectionOwnerId());
    }

    @Test
    void resolveLlmProfile_workspaceRowStillWinsWhenPresentAsLegacyData() {
        saveConnection("WORKSPACE", wsA.toString(), "deepseek", "default", true, "READY");
        saveRawProfile("workspace", null, wsA, profile("deepseek", "default", "deepseek-chat"));
        ConfigService.ResolvedLlmProfile resolved =
            configService.resolveLlmProfile(userA, wsA);
        assertEquals("WORKSPACE", resolved.connectionOwnerType());
        assertEquals(wsA.toString(), resolved.connectionOwnerId());
        assertEquals("workspace", resolved.profileScope());
    }

    @Test
    void resolveLlmProfile_userProfileDoesNotBorrowWorkspaceConnection() {
        saveConnection("WORKSPACE", wsA.toString(), "deepseek", "default", true, "READY");
        saveRawProfile("user", userA, null, profile("deepseek", "default", "deepseek-chat"));
        CpApiException error = assertThrows(CpApiException.class, () ->
            configService.resolveLlmProfile(userA, wsA));
        assertEquals("LLM_PROFILE_CONFLICT", error.getCode());
    }

    @Test
    void resolveLlmProfile_instanceProfileUsesConsumingUserConnection() {
        saveConnection("USER", userA.toString(), "deepseek", "default", true, "READY");
        saveConnection("WORKSPACE", wsA.toString(), "deepseek", "default", true, "READY");
        configService.putLayer("instance", "model-config",
            Map.of("profile", profile("deepseek", "default", "deepseek-chat")),
            "admin", null, null);
        ConfigService.ResolvedLlmProfile resolved =
            configService.resolveLlmProfile(userA, wsA);
        assertEquals("USER", resolved.connectionOwnerType());
        assertEquals(userA.toString(), resolved.connectionOwnerId());
        assertEquals("instance", resolved.profileScope());
        CpApiException error = assertThrows(CpApiException.class, () ->
            configService.resolveLlmProfile(null, wsA));
        assertEquals("LLM_PROFILE_CONFLICT", error.getCode());
    }

    @Test
    void resolveLlmProfile_userProfileFallsBackToInstanceConnection() {
        saveConnection("INSTANCE", instanceIdentity.ownerId(), "deepseek",
            "default", true, "READY");
        configService.putLayer("user", "model-config",
            Map.of("profile", profile("deepseek", "default", "deepseek-chat")),
            "user", userA, null);
        ConfigService.ResolvedLlmProfile resolved =
            configService.resolveLlmProfile(userA, wsA);
        assertEquals("INSTANCE", resolved.connectionOwnerType());
        assertEquals(instanceIdentity.ownerId(), resolved.connectionOwnerId());
        assertEquals("user", resolved.profileScope());
    }

    @Test
    void resolveLlmProfile_userProfilePrefersOwnOverInstanceConnection() {
        saveConnection("USER", userA.toString(), "deepseek", "default", true, "READY");
        saveConnection("INSTANCE", instanceIdentity.ownerId(), "deepseek",
            "default", true, "READY");
        saveRawProfile("user", userA, null, profile("deepseek", "default", "deepseek-chat"));
        ConfigService.ResolvedLlmProfile resolved =
            configService.resolveLlmProfile(userA, wsA);
        assertEquals("USER", resolved.connectionOwnerType());
        assertEquals(userA.toString(), resolved.connectionOwnerId());
    }

    @Test
    void resolveLlmProfile_instanceProfileFallsBackToInstanceConnection() {
        saveConnection("INSTANCE", instanceIdentity.ownerId(), "deepseek",
            "default", true, "READY");
        configService.putLayer("instance", "model-config",
            Map.of("profile", profile("deepseek", "default", "deepseek-chat")),
            "admin", null, null);
        ConfigService.ResolvedLlmProfile resolved =
            configService.resolveLlmProfile(userA, wsA);
        assertEquals("INSTANCE", resolved.connectionOwnerType());
        assertEquals("instance", resolved.profileScope());
    }

    @Test
    void putLayer_llmProfileUserLayerRejectedWhenOnlyWorkspaceConnection() {
        saveConnection("WORKSPACE", wsA.toString(), "deepseek", "default", true, "READY");
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () ->
            configService.putLayer("user", "model-config",
                Map.of("profile", profile("deepseek", "default", "deepseek-chat")),
                "user", userA, null));
        assertTrue(error.getMessage().contains(
            "No ready provider connection for profile: deepseek/default"));
    }

    @Test
    void putLayer_llmProfileWorkspaceLayerVerdictPrecedesConnectionValidation() {
        saveConnection("USER", userA.toString(), "deepseek", "default", true, "READY");
        ConfigService.ConfigAccessException refused =
                assertThrows(ConfigService.ConfigAccessException.class, () ->
            configService.putLayer("workspace", "model-config",
                Map.of("profile", profile("deepseek", "default", "deepseek-chat")),
                "user", null, wsA));
        assertTrue(refused.getMessage().contains("not writable at the workspace layer"));
    }

    @Test
    void resolveLlmProfile_conflictWhenConnectionMissing() {
        configService.putLayer("instance", "model-config",
            Map.of("profile", profile("deepseek", "default", "deepseek-chat")),
            "admin", null, null);
        CpApiException error = assertThrows(CpApiException.class, () ->
            configService.resolveLlmProfile(userA, wsA));
        assertEquals("LLM_PROFILE_CONFLICT", error.getCode());
    }

    @Test
    void putLayer_instanceAcceptsNonBuiltinCatalogProvider() {
        configService.putLayer("instance", "model-config",
            Map.of("profile", profile("openrouter", "default", "some-model")),
            "admin", null, null);
        assertEquals(profile("openrouter", "default", "some-model"),
            configService.layerEntries("instance", "model-config", null, null).get("profile"));
    }

    @Test
    void putLayer_rejectsProviderOutsideCatalog() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () ->
            configService.putLayer("instance", "model-config",
                Map.of("profile", profile("dashscope", "default", "some-model")),
                "admin", null, null));
        assertTrue(error.getMessage().contains("profile.providerId is unsupported: dashscope"));
    }

    @Test
    void putLayer_userCatalogProviderStillRequiresReadyConnection() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () ->
            configService.putLayer("user", "model-config",
                Map.of("profile", profile("openrouter", "default", "some-model")),
                "user", userA, null));
        assertTrue(error.getMessage().contains(
            "No ready provider connection for profile: openrouter/default"));
        saveConnection("USER", userA.toString(), "openrouter", true, "READY");
        configService.putLayer("user", "model-config",
            Map.of("profile", profile("openrouter", "default", "some-model")),
            "user", userA, null);
        assertEquals(profile("openrouter", "default", "some-model"),
            configService.layerEntries("user", "model-config", userA, null).get("profile"));
    }

    @Test
    void putLayer_loggingInstanceAppliesLevelDynamically() {
        try {
            configService.putLayer("instance", "logging",
                Map.of("levelCp", "DEBUG"), "admin", null, null);
            assertTrue(LoggerFactory.getLogger("com.cc01cc.p.xihe.cp").isDebugEnabled());
        } finally {
            configService.putLayer("instance", "logging",
                Map.of("levelCp", "INFO"), "admin", null, null);
        }
        assertFalse(LoggerFactory.getLogger("com.cc01cc.p.xihe.cp").isDebugEnabled());
    }
}
