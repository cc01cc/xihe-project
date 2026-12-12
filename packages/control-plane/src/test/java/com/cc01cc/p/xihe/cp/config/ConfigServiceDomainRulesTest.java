package com.cc01cc.p.xihe.cp.config;

import org.junit.jupiter.api.Test;
import com.cc01cc.p.xihe.cp.config.entity.ConfigEntity;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConfigServiceDomainRulesTest extends ConfigServiceTestBase {
    @Test
    void putLayer_jobPolicy_isInstanceAndWorkspaceWritableButNeverUserWritable() {
        configService.putLayer("instance", "job-policy",
            Map.of("defaultTimeoutSecs", "7200", "maxTimeoutSecs", "3600"), "admin", null, null);
        assertEquals("7200",
            configService.resolve("job-policy", "defaultTimeoutSecs", null, wsA));
        configService.putLayer("workspace", "job-policy",
            Map.of("defaultTimeoutSecs", "1800"), "user", null, wsA);
        assertEquals("1800",
            configService.resolve("job-policy", "defaultTimeoutSecs", null, wsA));
        assertEquals("workspace",
            configService.effective("job-policy", null, wsA).source());
        assertThrows(ConfigService.ConfigAccessException.class, () ->
            configService.putLayer("user", "job-policy",
                Map.of("defaultTimeoutSecs", "60"), "user", userA, null));
    }

    @Test
    void effective_jobPolicy_includesCodeDefaultsWhenUnset() {
        ConfigService.EffectiveConfig effective = configService.effective("job-policy", null, null);
        assertEquals("default", effective.source());
        assertEquals("3600", effective.entries().get("defaultTimeoutSecs"));
        assertEquals("0", effective.entries().get("maxTimeoutSecs"));
    }

    @Test
    void putLayer_jobPolicySchemaRejectsInvalidValues() {
        assertThrows(IllegalArgumentException.class, () ->
            configService.putLayer("instance", "job-policy",
                Map.of("defaultTimeoutSecs", "0"), "admin", null, null));
        assertThrows(IllegalArgumentException.class, () ->
            configService.putLayer("instance", "job-policy",
                Map.of("maxTimeoutSecs", "-1"), "admin", null, null));
        Map<String, String> extra = new java.util.LinkedHashMap<>();
        extra.put("defaultTimeoutSecs", "3600");
        extra.put("unknownField", "1");
        assertThrows(IllegalArgumentException.class, () ->
            configService.putLayer("instance", "job-policy", extra, "admin", null, null));
    }

    @Test
    void resolve_jobPolicy_envOverlayBeatsDatabaseRows() {
        configService.putLayer("instance", "job-policy",
            Map.of("defaultTimeoutSecs", "3600"), "admin", null, null);
        Object originalOverlay = org.springframework.test.util.ReflectionTestUtils
            .getField(configService, "envOverlay");
        Map<String, String> env = Map.of("XIHE_JOB_TIMEOUT_DEFAULT_SECS", "7200");
        org.springframework.test.util.ReflectionTestUtils.setField(
            configService, "envOverlay", new EnvOverlayRegistry(env::get));
        try {
            assertEquals("7200",
                configService.resolve("job-policy", "defaultTimeoutSecs", null, null));
            assertTrue(configService.envOverriddenKeys("job-policy")
                .contains("defaultTimeoutSecs"));
            assertEquals("env", configService.effective("job-policy", null, null).source());
        } finally {
            org.springframework.test.util.ReflectionTestUtils.setField(
                configService, "envOverlay", originalOverlay);
        }
    }

    @Test
    void importJsonc_acceptsJobPolicySection() {
        String jsonc = "{\"job-policy\":{\"defaultTimeoutSecs\":1800,\"maxTimeoutSecs\":600}}";
        configService.importJsonc(jsonc, "instance", null, null);
        Map<String, String> entries =
            configService.layerEntries("instance", "job-policy", null, null);
        assertEquals("1800", entries.get("defaultTimeoutSecs"));
        assertEquals("600", entries.get("maxTimeoutSecs"));
    }

    @Test
    void putLayer_runBudgetValuesAreUserAndWorkspaceWritable() {
        configService.putLayer("instance", "agent-config",
            Map.of("runMaxTurns", "25", "runMaxElapsedSeconds", "600", "runMaxTokens", "0"),
            "admin", null, null);
        configService.putLayer("user", "agent-config",
            Map.of("runMaxTurns", "10"), "user", userA, null);
        configService.putLayer("workspace", "agent-config",
            Map.of("runMaxTurns", "5"), "user", null, wsA);
        assertEquals("25", configService.resolve("agent-config", "runMaxTurns", null, null));
        assertEquals("10", configService.resolve("agent-config", "runMaxTurns", userA, null));
        assertEquals("5", configService.resolve("agent-config", "runMaxTurns", userA, wsA));
        assertEquals("workspace",
            configService.effective("agent-config", userA, wsA).source());
    }

    @Test
    void putLayer_runBudgetCeilingsAreInstanceOnly() {
        configService.putLayer("instance", "agent-config",
            Map.of("runMaxTurnsCeiling", "100",
                "runMaxElapsedSecondsCeiling", "3600",
                "runMaxTokensCeiling", "0"),
            "admin", null, null);
        assertEquals("100",
            configService.layerEntries("instance", "agent-config", null, null)
                .get("runMaxTurnsCeiling"));
        for (String key : List.of("runMaxTurnsCeiling", "runMaxElapsedSecondsCeiling",
                "runMaxTokensCeiling")) {
            assertThrows(ConfigService.ConfigAccessException.class, () ->
                configService.putLayer("user", "agent-config",
                    Map.of(key, "50"), "user", userA, null),
                "user layer must not write " + key);
            assertThrows(ConfigService.ConfigAccessException.class, () ->
                configService.putLayer("workspace", "agent-config",
                    Map.of(key, "50"), "user", null, wsA),
                "workspace layer must not write " + key);
        }
    }

    @Test
    void effective_runBudget_includesCodeDefaultsWhenUnset() {
        ConfigService.EffectiveConfig effective = configService.effective("agent-config", null, null);
        assertEquals("default", effective.source());
        assertEquals("25", effective.entries().get("runMaxTurns"));
        assertEquals("600", effective.entries().get("runMaxElapsedSeconds"));
        assertEquals("500000", effective.entries().get("runMaxTokens"));
        assertEquals("100", effective.entries().get("runMaxTurnsCeiling"));
        assertEquals("3600", effective.entries().get("runMaxElapsedSecondsCeiling"));
        assertEquals("1000000", effective.entries().get("runMaxTokensCeiling"));
    }

    @Test
    void putLayer_loopGuardValuesAreUserAndWorkspaceWritable() {
        configService.putLayer("instance", "agent-config",
            Map.of("loopRepeatWarn", "2", "loopWindowSize", "20"),
            "admin", null, null);
        configService.putLayer("user", "agent-config",
            Map.of("loopRepeatWarn", "3"), "user", userA, null);
        configService.putLayer("workspace", "agent-config",
            Map.of("loopRepeatWarn", "4"), "user", null, wsA);
        assertEquals("2", configService.resolve("agent-config", "loopRepeatWarn", null, null));
        assertEquals("3", configService.resolve("agent-config", "loopRepeatWarn", userA, null));
        assertEquals("4", configService.resolve("agent-config", "loopRepeatWarn", userA, wsA));
    }

    @Test
    void putLayer_loopGuardCeilingsAreInstanceOnly() {
        configService.putLayer("instance", "agent-config",
            Map.of("loopRepeatEscalateCeiling", "10", "loopWindowSizeCeiling", "50"),
            "admin", null, null);
        assertEquals("10",
            configService.layerEntries("instance", "agent-config", null, null)
                .get("loopRepeatEscalateCeiling"));
        for (String key : List.of("loopRepeatEscalateCeiling", "loopErrorRunEscalateCeiling",
                "loopStaleResultEscalateCeiling", "loopWindowSizeCeiling")) {
            assertThrows(ConfigService.ConfigAccessException.class, () ->
                configService.putLayer("user", "agent-config",
                    Map.of(key, "5"), "user", userA, null),
                "user layer must not write " + key);
            assertThrows(ConfigService.ConfigAccessException.class, () ->
                configService.putLayer("workspace", "agent-config",
                    Map.of(key, "5"), "user", null, wsA),
                "workspace layer must not write " + key);
        }
    }

    @Test
    void effective_loopGuard_includesCodeDefaultsWhenUnset() {
        ConfigService.EffectiveConfig effective =
            configService.effective("agent-config", null, null);
        assertEquals("default", effective.source());
        assertEquals("2", effective.entries().get("loopRepeatWarn"));
        assertEquals("3", effective.entries().get("loopRepeatRefuse"));
        assertEquals("5", effective.entries().get("loopRepeatEscalate"));
        assertEquals("3", effective.entries().get("loopErrorRunWarn"));
        assertEquals("5", effective.entries().get("loopErrorRunEscalate"));
        assertEquals("2", effective.entries().get("loopStaleResultWarn"));
        assertEquals("5", effective.entries().get("loopStaleResultEscalate"));
        assertEquals("20", effective.entries().get("loopWindowSize"));
        assertEquals("10", effective.entries().get("loopRepeatEscalateCeiling"));
        assertEquals("10", effective.entries().get("loopErrorRunEscalateCeiling"));
        assertEquals("10", effective.entries().get("loopStaleResultEscalateCeiling"));
        assertEquals("50", effective.entries().get("loopWindowSizeCeiling"));
    }

    @Test
    void putLayer_loopGuardDeclarationRejectsOutOfRangeValues() {
        assertThrows(IllegalArgumentException.class, () ->
            configService.putLayer("instance", "agent-config",
                Map.of("loopRepeatWarn", "0"), "admin", null, null));
        assertThrows(IllegalArgumentException.class, () ->
            configService.putLayer("instance", "agent-config",
                Map.of("loopWindowSize", "-3"), "admin", null, null));
        configService.putLayer("instance", "agent-config",
            Map.of("loopExemptTools", "[\"my_poll_tool\"]"), "admin", null, null);
        assertEquals("[\"my_poll_tool\"]",
            configService.layerEntries("instance", "agent-config", null, null)
                .get("loopExemptTools"));
        configService.putLayer("instance", "agent-config",
            Map.of("loopExemptTools", "[\"*\"]"), "admin", null, null);
        assertEquals("[\"*\"]",
            configService.layerEntries("instance", "agent-config", null, null)
                .get("loopExemptTools"));
    }

    @Test
    void putLayer_runBudgetSchemaRejectsInvalidValues() {
        assertThrows(IllegalArgumentException.class, () ->
            configService.putLayer("instance", "agent-config",
                Map.of("runMaxTurns", "-1"), "admin", null, null));
        assertThrows(IllegalArgumentException.class, () ->
            configService.putLayer("instance", "agent-config",
                Map.of("runMaxElapsedSecondsCeiling", "-5"), "admin", null, null));
        Map<String, String> extra = new java.util.LinkedHashMap<>();
        extra.put("runMaxTurns", "25");
        extra.put("unknownBudgetKey", "1");
        assertThrows(IllegalArgumentException.class, () ->
            configService.putLayer("instance", "agent-config", extra, "admin", null, null));
    }

    @Test
    void putLayer_runMaxTokensIsNotTreatedAsProviderSecret() {
        configService.putLayer("instance", "agent-config",
            Map.of("runMaxTokens", "65536"), "admin", null, null);
        assertEquals("65536", configService.layerEntries("instance", "agent-config", null, null)
            .get("runMaxTokens"));
    }

    @Test
    void putLayer_instanceAcceptsImageProfile() {
        configService.putLayer("instance", "model-config",
            Map.of("imageProfile", profile("deepseek", "default", "deepseek-image")),
            "admin", null, null);
        assertEquals(profile("deepseek", "default", "deepseek-image"),
            configService.layerEntries("instance", "model-config", null, null).get("imageProfile"));
    }

    @Test
    void putLayer_userLayerRejectsImageProfile() {
        saveConnection("USER", userA.toString(), "deepseek", "default", true, "READY");
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () ->
            configService.putLayer("user", "model-config",
                Map.of("imageProfile", profile("deepseek", "default", "deepseek-image")),
                "user", userA, null));
        assertTrue(error.getMessage().contains(
                "Key is instance-only and cannot be written at layer user: imageProfile"),
            error.getMessage());
    }

    @Test
    void putLayer_rejectsImageProfileOutsideCatalog() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () ->
            configService.putLayer("instance", "model-config",
                Map.of("imageProfile", profile("dashscope", "default", "some-image")),
                "admin", null, null));
        assertTrue(error.getMessage().contains("imageProfile.providerId is unsupported: dashscope"));
    }

    @Test
    void putLayer_imageProfileBlankClears() {
        configService.putLayer("instance", "model-config",
            Map.of("imageProfile", profile("deepseek", "default", "deepseek-image")),
            "admin", null, null);
        configService.putLayer("instance", "model-config",
            Map.of("imageProfile", ""), "admin", null, null);
        assertNull(configService.layerEntries("instance", "model-config", null, null)
            .get("imageProfile"));
    }

    @Test
    void putLayer_imageProfileRejectsPartialUnit() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () ->
            configService.putLayer("instance", "model-config",
                Map.of("imageProfile", "{\"providerId\":\"deepseek\"}"), "admin", null, null));
        assertTrue(error.getMessage().contains("complete providerId/connectionKey/model unit"),
            error.getMessage());
    }

    @Test
    void putLayer_modelParamsRoundTripAndClear() {
        String params = "{\"deepseek-chat\":{\"maxTokens\":8192,\"temperature\":\"0.6\",\"timeout\":60}}";
        configService.putLayer("instance", "model-config",
            Map.of("modelParams", params), "admin", null, null);
        assertEquals(params,
            configService.layerEntries("instance", "model-config", null, null).get("modelParams"));
        configService.putLayer("instance", "model-config",
            Map.of("modelParams", "{}"), "admin", null, null);
        assertNull(configService.layerEntries("instance", "model-config", null, null)
            .get("modelParams"));
    }

    @Test
    void putLayer_modelParamsStillRequiresAnObject() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () ->
            configService.putLayer("instance", "model-config",
                Map.of("modelParams", "[]"), "admin", null, null));
        assertTrue(error.getMessage().contains("expected json"), error.getMessage());
        configService.putLayer("instance", "model-config",
            Map.of("modelParams", "{\"deepseek-chat\":{\"temperature\":5,\"topP\":0.9}}"),
            "admin", null, null);
        assertEquals("{\"deepseek-chat\":{\"temperature\":5,\"topP\":0.9}}",
            configService.layerEntries("instance", "model-config", null, null).get("modelParams"));
    }

    @Test
    void meta_userExcludesInstanceOnlyKeysAndLoggingIsNotOverridable() {
        configService.putLayer("instance", "agent-config",
            Map.of("runMaxTurns", "25", "runMaxTurnsCeiling", "100", "instructions", "x"),
            "admin", null, null);
        configService.putLayer("instance", "logging", Map.of("logLevel", "INFO"), "admin", null, null);
        List<ConfigService.ConfigKeyMeta> runtime = configService.meta("user", "agent-config", userA, null);
        assertTrue(runtime.stream().noneMatch(item -> "instructions".equals(item.key())));
        assertTrue(runtime.stream().noneMatch(item -> "runMaxTurnsCeiling".equals(item.key())));
        ConfigService.ConfigKeyMeta turns = runtime.stream()
            .filter(item -> "runMaxTurns".equals(item.key())).findFirst().orElseThrow();
        assertEquals("instance", turns.source());
        assertTrue(turns.writable());
        assertFalse(turns.instanceEligible());
        ConfigService.ConfigKeyMeta logLevel = configService.meta("instance", "logging", null, null).stream()
            .filter(item -> "logLevel".equals(item.key())).findFirst().orElseThrow();
        assertTrue(logLevel.instanceEligible());
        assertFalse(logLevel.overridable());
    }

    @Test
    void meta_explicitTemplateWithoutRowIsNone() {
        ConfigEntity row = new ConfigEntity();
        row.setLayer("user");
        row.setUserId(userA);
        row.setDomain("model-config");
        row.setConfigKey("templates");
        row.setConfigValue("[]");
        row.setUpdatedBy("tester");
        repo.save(row);
        ConfigService.ConfigKeyMeta templates = configService.meta("user", "model-config", userA, null).stream()
            .filter(item -> "templates".equals(item.key())).findFirst().orElseThrow();
        assertEquals("user", templates.source());
        assertFalse(templates.defaultPresent());
        assertFalse(templates.instanceEligible());
        assertTrue(templates.writable());
        ConfigService.ConfigKeyMeta missing = configService.meta("workspace", "model-config", null, wsA).stream()
            .filter(item -> "templates".equals(item.key())).findFirst().orElse(null);
        assertNull(missing);
    }

    @Test
    void meta_sourceIsKeyLevelNotDomainLevel() {
        ConfigEntity instanceTemplates = new ConfigEntity();
        instanceTemplates.setLayer("instance");
        instanceTemplates.setDomain("model-config");
        instanceTemplates.setConfigKey("templates");
        instanceTemplates.setConfigValue("[]");
        instanceTemplates.setUpdatedBy("tester");
        ConfigEntity instanceProfile = new ConfigEntity();
        instanceProfile.setLayer("instance");
        instanceProfile.setDomain("model-config");
        instanceProfile.setConfigKey("profile");
        instanceProfile.setConfigValue("{\"providerId\":\"p\",\"connectionKey\":\"c\",\"model\":\"m\"}");
        instanceProfile.setUpdatedBy("tester");
        ConfigEntity userTemplates = new ConfigEntity();
        userTemplates.setLayer("user");
        userTemplates.setUserId(userA);
        userTemplates.setDomain("model-config");
        userTemplates.setConfigKey("templates");
        userTemplates.setConfigValue("[{\"id\":\"user-only\"}]");
        userTemplates.setUpdatedBy("tester");
        repo.saveAll(List.of(instanceTemplates, instanceProfile, userTemplates));
        List<ConfigService.ConfigKeyMeta> meta =
            configService.meta("user", "model-config", userA, null);
        ConfigService.ConfigKeyMeta templates = meta.stream()
            .filter(item -> "templates".equals(item.key())).findFirst().orElseThrow();
        assertEquals("user", templates.source(), "templates 本层有行 ⇒ user");
        ConfigService.ConfigKeyMeta profile = meta.stream()
            .filter(item -> "profile".equals(item.key())).findFirst().orElseThrow();
        assertEquals("instance", profile.source(), "同域另一个键必须回落到 instance");
        ConfigService.ConfigKeyMeta workspaceTemplates =
            configService.meta("workspace", "model-config", null, wsA).stream()
                .filter(item -> "templates".equals(item.key())).findFirst().orElseThrow();
        assertEquals("instance", workspaceTemplates.source(),
                "某层没设 templates 时必须回落到下一层，不得是 none");
    }

    @Test
    void meta_instanceDedicatedDomainIsNotEligible() {
        ConfigEntity row = new ConfigEntity();
        row.setLayer("instance");
        row.setDomain("model-config");
        row.setConfigKey("profile");
        row.setConfigValue("{\"providerId\":\"openai\"}");
        row.setUpdatedBy("tester");
        repo.save(row);
        ConfigService.ConfigKeyMeta profile = configService.meta("instance", "model-config", null, null).stream()
            .filter(item -> "profile".equals(item.key())).findFirst().orElseThrow();
        assertFalse(profile.instanceEligible());
        assertTrue(profile.overridable());
        assertEquals("instance", profile.source());
    }

    @Test
    void import_skipsEnvLockedKeys() {
        Object target = org.springframework.test.util.AopTestUtils.getUltimateTargetObject(configService);
        Object importer = org.springframework.test.util.AopTestUtils.getUltimateTargetObject(configJsoncIo);
        Object originalOverlay = org.springframework.test.util.ReflectionTestUtils
            .getField(target, "envOverlay");
        Object originalImporterOverlay = org.springframework.test.util.ReflectionTestUtils
            .getField(importer, "envOverlay");
        Map<String, String> env = Map.of("XIHE_JOB_TIMEOUT_DEFAULT_SECS", "7200");
        EnvOverlayRegistry overlay = new EnvOverlayRegistry(env::get);
        org.springframework.test.util.ReflectionTestUtils.setField(
            target, "envOverlay", overlay);
        org.springframework.test.util.ReflectionTestUtils.setField(
            importer, "envOverlay", overlay);
        try {
            ConfigService.ImportReport report = configService.importJsonc(
                "{\"job-policy\":{\"defaultTimeoutSecs\":7200,\"maxTimeoutSecs\":3600}}",
                "instance", null, null);
            assertEquals(1, report.skipped());
            assertEquals(1, report.imported());
            assertTrue(report.warnings().stream().anyMatch(item -> item.contains("env-locked")));
            Map<String, String> entries = configService.layerEntries("instance", "job-policy", null, null);
            assertNull(entries.get("defaultTimeoutSecs"));
            assertEquals("3600", entries.get("maxTimeoutSecs"));
        } finally {
            org.springframework.test.util.ReflectionTestUtils.setField(
                target, "envOverlay", originalOverlay);
            org.springframework.test.util.ReflectionTestUtils.setField(
                importer, "envOverlay", originalImporterOverlay);
        }
    }

    @Test
    void declaredDefaultsReachTheDomainResolverButNotResolveConfigured() {
        assertEquals("manual",
            configService.resolveDomain("approval-policy", userA, wsA).get("mode"));
        assertEquals("system",
            configService.resolveDomain("user-preference", userA, wsA).get("theme"));
        assertNull(configService.resolveConfigured("approval-policy", "mode", userA, wsA));
        assertNull(configService.resolveConfigured("user-preference", "theme", userA, wsA));
        assertNull(configService.resolveConfigured("model-config", "defaults", userA, wsA));
        assertEquals("manual",
            configService.resolveDomainWithReadFaceDefaults("approval-policy", userA, wsA).get("mode"));
        assertEquals(CONTEXT_POLICY_DEFAULTS,
            configService.resolveDomainWithReadFaceDefaults("model-config", userA, wsA).get("defaults"));
        assertEquals("system",
            configService.resolveDomainWithReadFaceDefaults("user-preference", userA, wsA).get("theme"));
    }
}
