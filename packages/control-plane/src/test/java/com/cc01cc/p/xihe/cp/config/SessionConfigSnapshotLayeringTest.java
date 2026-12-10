package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.chat.entity.SessionConfigOverrideEntity;
import com.cc01cc.p.xihe.cp.chat.repository.SessionConfigOverrideRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * task-1859: the Session document keeps the desired value beside the clamped effective one and
 * carries the bounds revision, so task-1860 can freeze exactly what admission saw.
 *
 * <p>Dependencies are stubs: this proves the snapshot contract, not a database row.</p>
 */
class SessionConfigSnapshotLayeringTest {

    private static final String DOMAIN = "agent-config";
    private static final String KEY = "runMaxTokens";

    private final ObjectMapper json = new ObjectMapper();

    @Test
    void desiredIsPreservedWhileEffectiveIsCappedAndRevisionIsVisible() {
        UUID sessionId = UUID.randomUUID();
        ConfigKeyRegistry registry = mock(ConfigKeyRegistry.class);
        ConfigService configs = mock(ConfigService.class);
        ConfigLayerBoundsService bounds = mock(ConfigLayerBoundsService.class);
        SessionConfigOverrideRepository overrides = mock(SessionConfigOverrideRepository.class);

        ConfigKeyRegistry.KeyDecl declaration = new ConfigKeyRegistry.KeyDecl(
                "agent-config.runMaxTokens", KEY, "int",
                json.getNodeFactory().numberNode(500000),
                new ConfigKeyRegistry.Constraint(BigDecimal.ZERO, null, null, null, null, null,
                        "reject", null),
                java.util.Set.of("instance", "user", "workspace", "workspace-default"),
                true, false, true, true);
        ConfigEffectiveBounds effective = ConfigEffectiveBounds.intersect(declaration,
                List.of(new ConfigEffectiveBounds.LayerBound(
                        ConfigLayerResolver.LAYER_INSTANCE, "-", null, new BigDecimal("500000"),
                        null, null, null, "reject")));

        when(registry.all()).thenReturn(List.of(declaration));
        when(registry.topLevelKeys(DOMAIN)).thenReturn(java.util.Set.of(KEY));
        when(registry.declaration(DOMAIN, KEY)).thenReturn(declaration);
        when(registry.sessionSurface(DOMAIN, KEY)).thenReturn(true);
        when(registry.sessionOverridable(DOMAIN, KEY)).thenReturn(true);
        when(registry.defaults(DOMAIN)).thenReturn(Map.of(KEY, "500000"));
        when(configs.resolveDomain(DOMAIN, null, null)).thenReturn(Map.of(KEY, "500000"));
        when(configs.layerEntries(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.eq(DOMAIN),
                org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.isNull()))
                .thenReturn(Map.of());
        when(bounds.effectiveForDomain(DOMAIN, null, null)).thenReturn(Map.of(DOMAIN + "." + KEY, effective));
        SessionConfigOverrideEntity desired = new SessionConfigOverrideEntity();
        desired.setSessionId(sessionId);
        desired.setConfigKey(DOMAIN + "." + KEY);
        desired.setValue("1000000");
        when(overrides.findBySessionIdOrderByConfigKeyAsc(sessionId)).thenReturn(List.of(desired));

        SessionConfigSnapshotService snapshots = new SessionConfigSnapshotService(
                registry, configs, bounds, overrides, json);
        JsonNode document = snapshots.compute(null, null, sessionId);
        JsonNode entry = document.path("values").path(DOMAIN + "." + KEY);

        assertEquals("500000", entry.path("v").asText());
        assertEquals("1000000", entry.path("desired").asText());
        assertTrue(entry.path("clamped").asBoolean());
        assertFalse(entry.path("boundsRevision").asText().isBlank());
        assertEquals(0, entry.path("bounds").path("max").decimalValue()
                .compareTo(new BigDecimal("500000")));
        assertTrue(entry.path("bounds").path("overridable").asBoolean());
        assertTrue(entry.path("bounds").path("sources").toString().contains("declaration"));
        assertEquals(ConfigSnapshotDigest.sha256(new java.util.TreeMap<String, String>(
                Map.of(DOMAIN + "." + KEY, effective.revision())).toString()),
                document.path("boundsRevision").asText());
        assertFalse(document.path("boundsSignature").asText().isBlank());
        JsonNode effectiveBoundsNode = document.path("effectiveBounds").path(DOMAIN + "." + KEY);
        assertEquals("500000", effectiveBoundsNode.path("max").asText());
        assertTrue(effectiveBoundsNode.path("overridable").asBoolean());
    }

    /**
     * A guardrail still appears in the document, but its bounds row says so: the editor must not
     * offer an edit and must not infer a range from the declaration alone.
     */
    @Test
    void guardrailBoundsAreMarkedInstanceOnly() {
        UUID sessionId = UUID.randomUUID();
        ConfigKeyRegistry registry = mock(ConfigKeyRegistry.class);
        ConfigService configs = mock(ConfigService.class);
        ConfigLayerBoundsService bounds = mock(ConfigLayerBoundsService.class);
        SessionConfigOverrideRepository overrides = mock(SessionConfigOverrideRepository.class);

        ConfigKeyRegistry.KeyDecl declaration = new ConfigKeyRegistry.KeyDecl(
                "agent-config.runMaxTurnsCeiling", "runMaxTurnsCeiling", "int",
                json.getNodeFactory().numberNode(50),
                new ConfigKeyRegistry.Constraint(BigDecimal.ZERO, null, null, null, null, null,
                        "reject", null),
                java.util.Set.of("instance"),
                true, false, true, false);
        ConfigEffectiveBounds effective = ConfigEffectiveBounds.intersect(declaration,
                List.of(new ConfigEffectiveBounds.LayerBound(
                        ConfigLayerResolver.LAYER_INSTANCE, "-", null, new BigDecimal("50"),
                        null, null, null, "reject")));

        when(registry.all()).thenReturn(List.of(declaration));
        when(registry.topLevelKeys(DOMAIN)).thenReturn(java.util.Set.of("runMaxTurnsCeiling"));
        when(registry.declaration(DOMAIN, "runMaxTurnsCeiling")).thenReturn(declaration);
        when(registry.sessionSurface(DOMAIN, "runMaxTurnsCeiling")).thenReturn(true);
        when(registry.sessionOverridable(DOMAIN, "runMaxTurnsCeiling")).thenReturn(false);
        when(registry.defaults(DOMAIN)).thenReturn(Map.of("runMaxTurnsCeiling", "50"));
        when(configs.resolveDomain(DOMAIN, null, null)).thenReturn(Map.of("runMaxTurnsCeiling", "50"));
        when(configs.layerEntries(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.eq(DOMAIN),
                org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.isNull())).thenReturn(Map.of());
        when(bounds.effectiveForDomain(DOMAIN, null, null))
                .thenReturn(Map.of("agent-config.runMaxTurnsCeiling", effective));
        when(overrides.findBySessionIdOrderByConfigKeyAsc(sessionId)).thenReturn(List.of());

        SessionConfigSnapshotService snapshots = new SessionConfigSnapshotService(
                registry, configs, bounds, overrides, json);
        JsonNode entry = snapshots.compute(null, null, sessionId)
                .path("values").path("agent-config.runMaxTurnsCeiling");

        assertEquals("50", entry.path("v").asText());
        assertFalse(entry.path("bounds").path("overridable").asBoolean());
        assertTrue(entry.path("bounds").path("instanceOnly").asBoolean());
        assertEquals("50", entry.path("bounds").path("max").asText());
    }

    @Test
    void domainsWithoutSessionSurfaceKeysAreNeverResolved() {
        ConfigKeyRegistry registry = mock(ConfigKeyRegistry.class);
        ConfigService configs = mock(ConfigService.class);
        ConfigLayerBoundsService bounds = mock(ConfigLayerBoundsService.class);
        SessionConfigOverrideRepository overrides = mock(SessionConfigOverrideRepository.class);
        ConfigKeyRegistry.KeyDecl declaration = new ConfigKeyRegistry.KeyDecl(
                "context-templates.defaultTemplate", "defaultTemplate", "string",
                json.getNodeFactory().nullNode(), null, java.util.Set.of("instance"),
                false, false, false, false);
        when(registry.all()).thenReturn(List.of(declaration));

        SessionConfigSnapshotService snapshots = new SessionConfigSnapshotService(
                registry, configs, bounds, overrides, json);

        JsonNode document = snapshots.compute(null, null, null);
        assertTrue(document.path("values").isEmpty());
        org.mockito.Mockito.verifyNoInteractions(configs, bounds, overrides);
    }
}
