package com.cc01cc.p.xihe.cp.config;

import org.junit.jupiter.api.Test;
import com.cc01cc.p.xihe.cp.config.entity.ConfigAuditEntity;
import com.cc01cc.p.xihe.cp.credentials.entity.Credential;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConfigServiceTest extends ConfigServiceTestBase {
    @Test
    void configKeyRegistryLoadsH2LayerArrays() {
        ConfigKeyRegistry.KeyDecl declaration =
                configKeyRegistry.declaration("agent-config", "defaultParticipants");
        assertNotNull(declaration);
        assertEquals(
                Set.of("instance", "user", "workspace", "workspace-default"),
                declaration.layers());
    }

    @Test
    void putLayer_instance_isScopedWithoutIdentifiers() {
        configService.putLayer("instance", "logging", Map.of("logLevel", "WARN"), "admin", null, null);
        Map<String, String> entries = configService.layerEntries("instance", "logging", null, null);
        assertEquals("WARN", entries.get("logLevel"));
    }

    @Test
    void defaultParticipants_humanEntryIsAcceptedOnEveryLayerThatCanCarryIt() {
        String value = String.format(HUMAN_ENTRY, userA);
        configService.putLayer("instance", "agent-config",
                Map.of("defaultParticipants", value), "admin", null, null);
        configService.putLayer("workspace-default", "agent-config",
                Map.of("defaultParticipants", value), "admin", null, null);
        configService.putLayer("user", "agent-config",
                Map.of("defaultParticipants", value), "user", userA, null);
        assertEquals(value, configService.layerEntries("instance", "agent-config", null, null)
                .get("defaultParticipants"));
    }

    @Test
    void defaultParticipants_agentEntryIsAcceptedAtTheUserLayer() {
        String value = String.format(AGENT_ENTRY, userA);
        configService.putLayer("user", "agent-config",
                Map.of("defaultParticipants", value), "user", userA, null);
        assertEquals(value,
                configService.layerEntries("user", "agent-config", userA, null)
                        .get("defaultParticipants"));
    }

    @Test
    void defaultParticipants_agentEntryIsAcceptedAtInstanceAndWorkspaceDefaultLayers() {
        String value = String.format(AGENT_ENTRY, userA);
        configService.putLayer("instance", "agent-config",
                Map.of("defaultParticipants", value), "admin", null, null);
        configService.putLayer("workspace-default", "agent-config",
                Map.of("defaultParticipants", value), "admin", null, null);
        assertEquals(value, configService.layerEntries("instance", "agent-config", null, null)
                .get("defaultParticipants"), "instance layer keeps the AGENT entry verbatim");
        assertEquals(value, configService.layerEntries("workspace-default", "agent-config", null, null)
                .get("defaultParticipants"), "workspace-default layer keeps the AGENT entry verbatim");
    }

    @Test
    void defaultParticipants_humanEntryCannotDefaultToTo() {
        String value = "[{\"principalKind\":\"HUMAN\",\"principalId\":\"" + userA
                + "\",\"deliveryDefaults\":[\"to\"]}]";
        IllegalArgumentException rejected = assertThrows(IllegalArgumentException.class,
                () -> configService.putLayer("user", "agent-config",
                        Map.of("defaultParticipants", value), "user", userA, null));
        assertTrue(rejected.getMessage().contains("cannot default to 'to'"), rejected.getMessage());
    }

    @Test
    void defaultParticipants_humanEntryStillCannotDefaultToTo() {
        String value = "[{\"principalKind\":\"HUMAN\",\"principalId\":\"" + userA
                + "\",\"role\":\"PRIMARY\",\"deliveryDefaults\":[\"to\"]}]";
        IllegalArgumentException rejected = assertThrows(IllegalArgumentException.class,
                () -> configService.putLayer("user", "agent-config",
                        Map.of("defaultParticipants", value), "user", userA, null));
        assertTrue(rejected.getMessage().contains("cannot default to 'to'"), rejected.getMessage());
    }

    @Test
    void resolve_modelConfigIsInstanceOnlyAtTheUserLayer() {
        configService.putLayer("instance", "model-config",
            Map.of("imageProvider", "inst"), "admin", null, null);
        ConfigService.ConfigAccessException rejected = assertThrows(
            ConfigService.ConfigAccessException.class, () ->
            configService.putLayer("user", "model-config",
                Map.of("imageProvider", "usr"), "user", userA, null));
        assertTrue(rejected.getMessage().contains("instance-only"), rejected.getMessage());
        ConfigService.ConfigAccessException refused =
                assertThrows(ConfigService.ConfigAccessException.class, () ->
            configService.putLayer("workspace", "model-config",
                Map.of("imageProvider", "wrk"), "user", null, wsA));
        assertTrue(refused.getMessage().contains("not writable at the workspace layer"));
        assertEquals("inst",
            configService.resolveDomain("model-config", null, null).get("imageProvider"));
        assertEquals("inst",
            configService.resolveDomain("model-config", userA, wsA).get("imageProvider"));
    }

    @Test
    void resolve_userLayerIsIsolatedByUserId() {
        configService.putLayer("user", "model-config",
            Map.of("models", "{\"m\":\"u-a\"}"), "user", userA, null);
        configService.putLayer("user", "model-config",
            Map.of("models", "{\"m\":\"u-b\"}"), "user", userB, null);
        assertEquals("{\"m\":\"u-a\"}",
            configService.resolveDomain("model-config", userA, null).get("models"));
        assertEquals("{\"m\":\"u-b\"}",
            configService.resolveDomain("model-config", userB, null).get("models"));
    }

    @Test
    void resolve_workspaceLayerIsIsolatedByWorkspaceId() {
        configService.putLayer("workspace", "agent-config",
            Map.of("runMaxTurns", "256"), "user", null, wsA);
        configService.putLayer("workspace", "agent-config",
            Map.of("runMaxTurns", "2048"), "user", null, wsB);
        assertEquals("256", configService.resolveDomain("agent-config", null, wsA).get("runMaxTurns"));
        assertEquals("2048", configService.resolveDomain("agent-config", null, wsB).get("runMaxTurns"));
    }

    @Test
    void effective_includesCodeDefaultsWhenUnset() {
        ConfigService.EffectiveConfig effective = configService.effective("rag", null, null);
        assertEquals("default", effective.source());
        assertEquals("1000", effective.entries().get("chunkSize"));
        assertEquals("5", effective.entries().get("topK"));
        assertNotNull(effective.revision());
    }

    @Test
    void effective_revisionChangesWhenRowsChange() {
        ConfigService.EffectiveConfig before = configService.effective("logging", null, null);
        configService.putLayer("instance", "logging", Map.of("logLevel", "DEBUG"), "admin", null, null);
        ConfigService.EffectiveConfig after = configService.effective("logging", null, null);
        assertNotEquals(before.revision(), after.revision());
        assertEquals("instance", after.source());
    }

    @Test
    void putLayer_userLoggingDomain_isRejected() {
        assertThrows(ConfigService.ConfigAccessException.class, () ->
            configService.putLayer("user", "logging", Map.of("logLevel", "DEBUG"), "user", userA, null));
    }

    @Test
    void putLayer_userPreferenceAtWorkspaceLayer_isRejected() {
        assertThrows(ConfigService.ConfigAccessException.class, () ->
            configService.putLayer("workspace", "user-preference", Map.of("theme", "dark"), "user", null, wsA));
    }

    @Test
    void putLayer_approvalPolicyIsWorkspaceWritableButNeverUserWritable() {
        configService.putLayer("workspace", "approval-policy", Map.of("mode", "auto"), "user", null, wsA);
        assertEquals("auto", configService.resolve("approval-policy", "mode", null, wsA));
        assertThrows(ConfigService.ConfigAccessException.class, () ->
            configService.putLayer("user", "approval-policy", Map.of("mode", "auto"), "user", userA, null));
    }

    @Test
    void putLayer_approvalPolicyAtInstanceLayer_isAcceptedAsDefaultOverriddenByWorkspace() {
        configService.putLayer("instance", "approval-policy", Map.of("mode", "auto"), "admin", null, null);
        assertEquals("auto", configService.resolve("approval-policy", "mode", null, wsA));
        assertEquals("instance", configService.effective("approval-policy", null, wsA).source());
        configService.putLayer("workspace", "approval-policy", Map.of("mode", "manual"), "user", null, wsA);
        assertEquals("manual", configService.resolve("approval-policy", "mode", null, wsA));
        assertEquals("workspace", configService.effective("approval-policy", null, wsA).source());
    }

    @Test
    void putLayer_unknownApprovalMode_isRejectedBySchema() {
        assertThrows(IllegalArgumentException.class, () ->
            configService.putLayer("workspace", "approval-policy", Map.of("mode", "yolo"), "user", null, wsA));
    }

    @Test
    void putLayer_instructionsAtUserLayer_isRejected() {
        configService.putLayer("instance", "agent-config",
            Map.of("instructions", "baseline prompt"), "admin", null, null);
        assertThrows(ConfigService.ConfigAccessException.class, () ->
            configService.putLayer("user", "agent-config",
                Map.of("instructions", "override"), "user", userA, null));
        configService.putLayer("user", "agent-config",
            Map.of("useRegistry", "true"), "user", userA, null);
    }

    @Test
    void putLayer_providerSecrets_areRejectedAtEveryLayer() {
        assertThrows(ConfigService.ConfigOwnershipException.class, () ->
            configService.putLayer("instance", "model-config",
                Map.of("openaiApiKey", "sk-test"), "admin", null, null));
        assertThrows(ConfigService.ConfigOwnershipException.class, () ->
            configService.putLayer("user", "model-config",
                Map.of("deepseekApiKey", "sk-test"), "user", userA, null));
    }

    @Test
    void putLayer_unknownDomain_isRejected() {
        assertThrows(IllegalArgumentException.class, () ->
            configService.putLayer("instance", "nonexistent-domain",
                Map.of("key", "value"), "admin", null, null));
    }

    @Test
    void putLayer_withValidation_rejectsInvalidData() {
        assertThrows(IllegalArgumentException.class, () ->
            configService.putLayer("instance", "logging",
                Map.of("logLevel", "INVALID_LEVEL"), "admin", null, null));
    }

    @Test
    void putLayer_extraProperty_rejectedByAdditionalProperties() {
        Map<String, String> entries = new java.util.LinkedHashMap<>();
        entries.put("logLevel", "INFO");
        entries.put("unknownField", "value");
        assertThrows(IllegalArgumentException.class, () ->
            configService.putLayer("instance", "logging", entries, "admin", null, null));
    }

    @Test
    void putLayer_embeddingEmptyMap_clearsTheWholeUnitToInherit() {
        String unit = "{\"providerId\":\"dashscope-qwen\",\"connectionKey\":\"emb\",\"model\":\"tongyi-embedding-vision-flash-2026-03-06\"}";
        configService.putLayer("user", "embedding", Map.of("profile", unit), "tester", userA, null);
        assertEquals(unit, configService.layerEntries("user", "embedding", userA, null).get("profile"));
        configService.putLayer("user", "embedding", Map.of(), "tester", userA, null);
        assertTrue(configService.layerEntries("user", "embedding", userA, null).isEmpty(),
                "an empty embedding PUT must remove the whole-unit row so the layer inherits again");
    }

    @Test
    void deleteKey_removesEntryAndCreatesAudit() {
        configService.putLayer("instance", "logging", Map.of("logLevel", "DEBUG"), "admin", null, null);
        configService.deleteKey("instance", "logging", "logLevel", "tester", null, null);
        assertNull(configService.layerEntries("instance", "logging", null, null).get("logLevel"));
        List<ConfigAuditEntity> audits = auditRepo.findAll();
        assertFalse(audits.isEmpty(), "delete should create an audit entry");
    }

    @Test
    void putLayer_createsAuditEntryWithNewLayerValue() {
        configService.putLayer("instance", "model-config",
            Map.of("imageProvider", "deepseek"), "tester", null, null);
        List<ConfigAuditEntity> audits = auditRepo.findAll();
        assertFalse(audits.isEmpty());
        ConfigAuditEntity audit = audits.get(audits.size() - 1);
        assertEquals("instance", audit.getLayer());
        assertEquals("deepseek", audit.getNewValue());
        assertEquals("tester", audit.getChangedBy());
    }

    @Test
    void importJsonc_writesInstanceLayer() {
        String jsonc = "{\n  // comment\n  \"logging\": { \"logLevel\": \"TRACE\" }\n}";
        configService.importJsonc(jsonc, "instance", null, null);
        assertEquals("TRACE", configService.layerEntries("instance", "logging", null, null).get("logLevel"));
    }

    @Test
    void importJsonc_acceptsNumericValues() {
        String jsonc = "{\"job-policy\":{\"defaultTimeoutSecs\":30}}";
        configService.importJsonc(jsonc, "instance", null, null);
        Map<String, String> entries = configService.layerEntries("instance", "job-policy", null, null);
        assertEquals("30", entries.get("defaultTimeoutSecs"));
    }

    @Test
    void importJsonc_invalidContent_throws() {
        assertThrows(IllegalArgumentException.class, () ->
            configService.importJsonc("not json", "instance", null, null));
    }

    @Test
    void importJsonc_mergesByDomainWithoutDroppingOtherKeys() {
        configService.importJsonc(
            "{\"model-config\":{\"imageProvider\":\"deepseek\",\"modelParams\":\"{\\\"m\\\":{}}\"}}",
            "instance", null, null);
        configService.importJsonc(
            "{\"model-config\":{\"imageProvider\":\"xiaomi\"}}", "instance", null, null);
        Map<String, String> entries = configService.layerEntries("instance", "model-config", null, null);
        assertEquals("xiaomi", entries.get("imageProvider"));
        assertEquals("{\"m\":{}}", entries.get("modelParams"));
    }

    @Test
    void putLayer_contextPolicyAcceptsStructuredJsonText() {
        String defaults = "{\"softThresholdPct\":0.8,\"hardThresholdPct\":0.95,\"keepRecentMessages\":30}";
        configService.putLayer("instance", "model-config",
            Map.of("defaults", defaults), "admin", null, null);
        assertEquals(defaults,
            configService.layerEntries("instance", "model-config", null, null).get("defaults"));
    }

    @Test
    void putLayer_contextPolicyRejectsMalformedOrWrongShapeJsonText() {
        assertThrows(IllegalArgumentException.class, () ->
            configService.putLayer("instance", "model-config",
                Map.of("defaults", "{not json"), "admin", null, null));
        assertThrows(IllegalArgumentException.class, () ->
            configService.putLayer("instance", "model-config",
                Map.of("defaults", "{\"softThresholdPct\":\"high\"}"), "admin", null, null));
    }

    @Test
    void importJsonc_preservesNestedStructuredValues() {
        configService.importJsonc(
            "{\"model-config\":{\"defaults\":{\"softThresholdPct\":0.8}}}", "instance", null, null);
        String stored = configService.layerEntries("instance", "model-config", null, null).get("defaults");
        assertNotNull(stored);
        assertTrue(stored.contains("softThresholdPct"),
            "nested value should round-trip as JSON text: " + stored);
    }

    @Test
    void exportJsonc_returnsInstanceKeys() {
        configService.putLayer("instance", "logging", Map.of("logLevel", "INFO"), "admin", null, null);
        String exported = configService.exportJsonc("instance", null, null);
        assertTrue(exported.contains("logLevel"));
        assertTrue(exported.contains("INFO"));
    }

    @Test
    void overrides_returnsExplicitLayerRowsPerDomain() {
        configService.putLayer("instance", "model-config",
            Map.of("models", "{\"m\":\"inst\"}", "imageProvider", "inst"),
            "admin", null, null);
        configService.putLayer("user", "model-config",
            Map.of("models", "{\"m\":\"usr\"}"), "user", userA, null);
        configService.putLayer("user", "agent-profile",
            Map.of("userName", "Alice"), "user", userA, null);
        configService.putLayer("workspace", "job-policy",
            Map.of("defaultTimeoutSecs", "120"), "user", userA, wsA);
        Map<String, Map<String, String>> userOverrides = configService.overrides(
            "user", List.of("model-config", "agent-profile"), userA, wsA);
        assertEquals(Map.of("models", "{\"m\":\"usr\"}"), userOverrides.get("model-config"));
        assertEquals(Map.of("userName", "Alice"), userOverrides.get("agent-profile"));
        Map<String, Map<String, String>> workspaceOverrides = configService.overrides(
            "workspace", List.of("model-config", "agent-profile", "job-policy"), userA, wsA);
        assertFalse(workspaceOverrides.containsKey("model-config"),
                "no model-config row can exist at the workspace layer after T2.4");
        assertFalse(workspaceOverrides.containsKey("agent-profile"));
        assertEquals(Map.of("defaultTimeoutSecs", "120"), workspaceOverrides.get("job-policy"));
    }

    @Test
    void overrides_areScopedByUserAndWorkspace() {
        configService.putLayer("user", "agent-config",
            Map.of("runMaxTurns", "60"), "user", userA, null);
        configService.putLayer("workspace", "agent-config",
            Map.of("runMaxTurns", "120"), "user", userA, wsA);
        assertTrue(configService.overrides(
            "user", List.of("agent-config"), userB, wsA).isEmpty());
        assertTrue(configService.overrides(
            "workspace", List.of("agent-config"), userA, wsB).isEmpty());
    }

    @Test
    void overrides_omitDomainsWithoutRows() {
        assertTrue(configService.overrides(
            "user", List.of("model-config", "agent-profile"), userA, wsA).isEmpty());
    }

    @Test
    void envOverriddenKeys_hasNoOverlayForRunOverrideDomains() {
        assertTrue(configService.envOverriddenKeys("model-config").isEmpty());
        assertTrue(configService.envOverriddenKeys("agent-profile").isEmpty());
    }

    @Test
    void exportJsonc_emptyConnectionsHasNoCredentialSection() {
        configService.putLayer("instance", "logging", Map.of("logLevel", "INFO"), "admin", null, null);
        String exported = configService.exportJsonc("instance", null, null, false);
        assertTrue(exported.contains("logLevel"));
        assertFalse(exported.contains("provider-connections"));
    }

    @Test
    void exportJsonc_includesConnectionMetadataAndHonorsIncludeSecrets() {
        UUID id = UUID.randomUUID();
        String ownerId = userA.toString();
        Credential credential = new Credential();
        UUID credentialId = UUID.randomUUID();
        credential.setId(credentialId);
        credential.setOwnerType(Credential.OWNER_USER);
        credential.setOwnerId(ownerId);
        credential.setLabel("Personal");
        credential.setKind(Credential.KIND_TOKEN);
        credential.setDeliveryTier(Credential.TIER_LEASE);
        credential.setStatus(Credential.STATUS_ACTIVE);
        credential.setKeyVersion(credentialEncryption.currentVersion());
        credential.setFingerprint("fingerprint");
        credential.setSecretCiphertext(credentialEncryption.encrypt(
                "{\"token\":\"sk-export-secret\"}",
                com.cc01cc.p.xihe.cp.credentials.CredentialAad.formatV2(credentialId.toString(),
                        Credential.OWNER_USER, ownerId, credential.getKind(), credential.getRevision(),
                        credential.getKeyVersion())));
        credentials.save(credential);
        ProviderConnection connection = new ProviderConnection();
        connection.setId(id);
        connection.setOwnerType("USER");
        connection.setOwnerId(ownerId);
        connection.setProviderId("deepseek");
        connection.setConnectionKey("default");
        connection.setApiTypeId("openai-chat-completions");
        connection.setApiTypeVersion(1);
        connection.setLabel("Personal");
        connection.setEnabled(true);
        connection.setStatus("READY");
        connection.setModelDiscovery("manual");
        connection.setManualModels("[\"deepseek-chat\"]");
        connection.setCredentialId(credentialId);
        providerConnections.save(connection);
        String withSecrets = configService.exportJsonc("instance", null, null, true);
        assertTrue(withSecrets.contains("provider-connections"));
        assertTrue(withSecrets.contains("READY"));
        assertTrue(withSecrets.contains("manual"));
        assertTrue(withSecrets.contains("sk-export-secret"));
        assertFalse(withSecrets.contains("credential_ciphertext"));
        String withoutSecrets = configService.exportJsonc("instance", null, null, false);
        assertTrue(withoutSecrets.contains("label"));
        assertFalse(withoutSecrets.contains("sk-export-secret"));
        assertFalse(withoutSecrets.contains("apiKey"));
        assertFalse(withoutSecrets.contains("credential_ciphertext"));
    }

    @Test
    void importJsonc_skipsProviderConnectionsWithWarnings() {
        String content = "{\"logging\":{\"logLevel\":\"WARN\"},"
            + "\"provider-connections\":[{\"providerId\":\"deepseek\",\"apiKey\":\"sk-x\"}]}";
        ConfigService.ImportReport report = configService.importJsonc(content, "instance", null, null);
        assertEquals(1, report.imported());
        assertEquals(1, report.skipped());
        assertTrue(report.warnings().get(0).contains("never restore credentials"));
        assertEquals(0, providerConnections.count());
    }
}
