package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.provider.ProviderCatalogService;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * task-1727: the credential step must also bind the model intent that a new Session resolves first.
 * These tests are intentionally on the seeder method (the single seed-scoped writer), not a mocked
 * controller: they assert exactly which principals get a PATCH-shaped settings write and that an
 * existing operator choice is not overwritten.
 */
class FirstRunProviderBindingTest {

    private static final UUID OWNER_ID = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID LEAD_ID = UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static final UUID WORKER_A_ID = UUID.fromString("33333333-3333-4333-8333-333333333333");
    private static final UUID WORKER_B_ID = UUID.fromString("44444444-4444-4444-8444-444444444444");
    private static final String DEFAULT_AGENT_KEY = "defaultAgentPrincipalId";

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void bindsOnlySeededSubjectsAndUsesTheCatalogDefaultModel() {
        AgentPrincipalRepository principals = mock(AgentPrincipalRepository.class);
        AgentPrincipalService service = mock(AgentPrincipalService.class);
        ConfigService config = mock(ConfigService.class);
        when(config.instanceValue("agent-config", DEFAULT_AGENT_KEY)).thenReturn(null);
        FirstRunContentSeeder seeder = seeder(service, principals, catalog(), config);
        when(principals.findByCreatedByUserId(OWNER_ID.toString())).thenReturn(List.of(
                principal(LEAD_ID, FirstRunContentSeeder.LEAD_NAME, null, null),
                principal(WORKER_A_ID, "WorkerA", null, null),
                principal(WORKER_B_ID, "WorkerB", null, null),
                principal(UUID.randomUUID(), "OtherAgent", null, null)));
        int updated = seeder.applyModelIntentToSeededSubjects(owner(), "deepseek");

        assertEquals(3, updated, "Lead/WorkerA/WorkerB are the seed's subject set");
        ArgumentCaptor<AgentPrincipalService.PrincipalSettingsPatch> patches =
                ArgumentCaptor.forClass(AgentPrincipalService.PrincipalSettingsPatch.class);
        verify(service, times(3))
                .applyPrincipalSettings(eq(OWNER_ID.toString()), any(), patches.capture());
        for (AgentPrincipalService.PrincipalSettingsPatch patch : patches.getAllValues()) {
            assertEquals("deepseek", patch.defaultModelProvider());
            assertEquals("deepseek-flash", patch.defaultModelName());
        }
    }

    @Test
    void preservesAnExistingModelIntent() {
        AgentPrincipalRepository principals = mock(AgentPrincipalRepository.class);
        AgentPrincipalService service = mock(AgentPrincipalService.class);
        ConfigService config = mock(ConfigService.class);
        when(config.instanceValue("agent-config", DEFAULT_AGENT_KEY)).thenReturn(LEAD_ID.toString());
        ProviderCatalogService catalog = catalog();
        when(principals.findByCreatedByUserId(OWNER_ID.toString())).thenReturn(List.of(
                principal(LEAD_ID, FirstRunContentSeeder.LEAD_NAME, "deepseek", "deepseek-v4-pro"),
                principal(WORKER_A_ID, "WorkerA", "deepseek", "deepseek-flash"),
                principal(WORKER_B_ID, "WorkerB", "deepseek", "deepseek-flash")));

        FirstRunContentSeeder seeder = seeder(service, principals, catalog, config);
        assertEquals(0, seeder.applyModelIntentToSeededSubjects(owner(), "deepseek"));
        verify(service, never()).applyPrincipalSettings(any(), any(), any());
    }

    @Test
    void failsWhenTheSeedSubjectsCannotBeResolved() {
        AgentPrincipalRepository principals = mock(AgentPrincipalRepository.class);
        AgentPrincipalService service = mock(AgentPrincipalService.class);
        ConfigService config = mock(ConfigService.class);
        when(config.instanceValue("agent-config", DEFAULT_AGENT_KEY)).thenReturn(null);
        ProviderCatalogService catalog = catalog();
        when(principals.findByCreatedByUserId(OWNER_ID.toString())).thenReturn(List.of());

        FirstRunContentSeeder seeder = seeder(service, principals, catalog, config);
        var failure = assertThrows(CpApiException.class,
                () -> seeder.bindSeededAgentsToProvider(owner(), "deepseek"));
        assertEquals(FirstRunContentSeeder.FIRST_RUN_AGENT_BINDING_FAILED_CODE, failure.getCode());
    }

    @Test
    void repairsAnEmptyDefaultAgentPointerWithoutOverwritingAnExistingOne() {
        AgentPrincipalRepository principals = mock(AgentPrincipalRepository.class);
        AgentPrincipalService service = mock(AgentPrincipalService.class);
        ConfigService config = mock(ConfigService.class);
        when(principals.findByCreatedByUserId(OWNER_ID.toString())).thenReturn(List.of(
                principal(LEAD_ID, FirstRunContentSeeder.LEAD_NAME, "deepseek", "deepseek-flash"),
                principal(WORKER_A_ID, "WorkerA", "deepseek", "deepseek-flash"),
                principal(WORKER_B_ID, "WorkerB", "deepseek", "deepseek-flash")));
        when(config.instanceValue("agent-config", DEFAULT_AGENT_KEY)).thenReturn(null);

        FirstRunContentSeeder seeder = seeder(service, principals, catalog(), config);
        int repaired = seeder.bindSeededAgentsToProvider(owner(), "deepseek");

        assertEquals(0, repaired, "the return value counts model writes; the pointer is repaired separately");
        verify(config).putLayer(eq("instance"), eq("agent-config"),
                eq(Map.of(DEFAULT_AGENT_KEY, LEAD_ID.toString())), any(), eq(null), eq(null));

        when(config.instanceValue("agent-config", DEFAULT_AGENT_KEY)).thenReturn(WORKER_A_ID.toString());
        int replay = seeder.bindSeededAgentsToProvider(owner(), "deepseek");
        assertEquals(0, replay, "an operator's existing default pointer is never replaced");
    }

    @Test
    void firstInstallWritesModelsBeforeChoosingLeadAsTheDefaultAgent() {
        AgentPrincipalRepository principals = mock(AgentPrincipalRepository.class);
        AgentPrincipalService service = mock(AgentPrincipalService.class);
        ConfigService config = mock(ConfigService.class);
        when(config.instanceValue("agent-config", DEFAULT_AGENT_KEY)).thenReturn(null);
        List<AgentPrincipal> seeded = new java.util.ArrayList<>(List.of(
                principal(LEAD_ID, FirstRunContentSeeder.LEAD_NAME, null, null),
                principal(WORKER_A_ID, "WorkerA", null, null),
                principal(WORKER_B_ID, "WorkerB", null, null)));
        when(principals.findByCreatedByUserId(OWNER_ID.toString())).thenReturn(seeded);
        doAnswer(invocation -> {
            UUID principalId = invocation.getArgument(1);
            AgentPrincipalService.PrincipalSettingsPatch patch = invocation.getArgument(2);
            seeded.stream().filter(item -> principalId.equals(item.getId())).findFirst()
                    .ifPresent(item -> {
                        if (patch.defaultModelProviderPresent()) {
                            item.setDefaultModelProvider(patch.defaultModelProvider());
                        }
                        if (patch.defaultModelNamePresent()) {
                            item.setDefaultModelName(patch.defaultModelName());
                        }
                    });
            return null;
        }).when(service).applyPrincipalSettings(any(), any(), any());

        FirstRunContentSeeder seeder = seeder(service, principals, catalog(), config);
        int updated = seeder.bindSeededAgentsToProvider(owner(), "deepseek");

        assertEquals(3, updated, "the return value counts model writes, not the pointer repair");
        verify(service, times(3)).applyPrincipalSettings(eq(OWNER_ID.toString()), any(), any());
        verify(config).putLayer(eq("instance"), eq("agent-config"),
                eq(Map.of(DEFAULT_AGENT_KEY, LEAD_ID.toString())), any(), eq(null), eq(null));
    }

    @Test
    void fillsTheModelOfAnExistingDefaultAgentButKeepsAnExplicitOne() {
        AgentPrincipalRepository principals = mock(AgentPrincipalRepository.class);
        AgentPrincipalService service = mock(AgentPrincipalService.class);
        ConfigService config = mock(ConfigService.class);
        AgentPrincipal lead = principal(LEAD_ID, FirstRunContentSeeder.LEAD_NAME, "deepseek", "deepseek-flash");
        when(config.instanceValue("agent-config", DEFAULT_AGENT_KEY)).thenReturn(LEAD_ID.toString());
        when(principals.findById(LEAD_ID)).thenReturn(java.util.Optional.of(lead));
        when(principals.findByCreatedByUserId(OWNER_ID.toString())).thenReturn(List.of(
                lead,
                principal(WORKER_A_ID, "WorkerA", "deepseek", "deepseek-flash"),
                principal(WORKER_B_ID, "WorkerB", "deepseek", "deepseek-flash")));

        FirstRunContentSeeder seeder = seeder(service, principals, catalog(), config);
        assertEquals(0, seeder.bindSeededAgentsToProvider(owner(), "deepseek"),
                "an explicit default-Agent model is not overwritten");
        verify(service, never()).applyPrincipalSettings(any(), any(), any());

        AgentPrincipal empty = principal(LEAD_ID, FirstRunContentSeeder.LEAD_NAME, null, null);
        when(principals.findById(LEAD_ID)).thenReturn(java.util.Optional.of(empty));
        when(principals.findByCreatedByUserId(OWNER_ID.toString())).thenReturn(List.of(
                empty,
                principal(WORKER_A_ID, "WorkerA", null, null),
                principal(WORKER_B_ID, "WorkerB", null, null)));

        assertEquals(3, seeder.bindSeededAgentsToProvider(owner(), "deepseek"),
                "the return value counts model writes, including the default Agent's empty model");
        verify(service, times(3)).applyPrincipalSettings(
                eq(OWNER_ID.toString()), any(), any());
        verify(config, never()).putLayer(any(), any(), any(), any(), any(), any());
    }

    @Test
    void repairsOnlyTheMissingProviderHalfAndKeepsTheCatalogModel() {
        AgentPrincipalRepository principals = mock(AgentPrincipalRepository.class);
        AgentPrincipalService service = mock(AgentPrincipalService.class);
        ConfigService config = mock(ConfigService.class);
        when(config.instanceValue("agent-config", DEFAULT_AGENT_KEY)).thenReturn(LEAD_ID.toString());
        when(principals.findByCreatedByUserId(OWNER_ID.toString())).thenReturn(List.of(
                principal(LEAD_ID, FirstRunContentSeeder.LEAD_NAME, null, "deepseek-v4-pro"),
                principal(WORKER_A_ID, "WorkerA", "deepseek", "deepseek-flash"),
                principal(WORKER_B_ID, "WorkerB", "deepseek", "deepseek-flash")));

        int updated = seeder(service, principals, catalog(), config)
                .applyModelIntentToSeededSubjects(owner(), "deepseek");

        assertEquals(1, updated, "only the half-missing default Agent needs a write");
        ArgumentCaptor<AgentPrincipalService.PrincipalSettingsPatch> patch =
                ArgumentCaptor.forClass(AgentPrincipalService.PrincipalSettingsPatch.class);
        verify(service).applyPrincipalSettings(eq(OWNER_ID.toString()), eq(LEAD_ID), patch.capture());
        assertTrue(patch.getValue().defaultModelProviderPresent());
        assertEquals("deepseek", patch.getValue().defaultModelProvider());
        assertFalse(patch.getValue().defaultModelNamePresent(),
                "an operator's catalog-valid model is never overwritten");
    }

    @Test
    void repairsOnlyTheMissingModelHalfWithTheCatalogDefault() {
        AgentPrincipalRepository principals = mock(AgentPrincipalRepository.class);
        AgentPrincipalService service = mock(AgentPrincipalService.class);
        ConfigService config = mock(ConfigService.class);
        when(config.instanceValue("agent-config", DEFAULT_AGENT_KEY)).thenReturn(LEAD_ID.toString());
        when(principals.findByCreatedByUserId(OWNER_ID.toString())).thenReturn(List.of(
                principal(LEAD_ID, FirstRunContentSeeder.LEAD_NAME, "deepseek", null),
                principal(WORKER_A_ID, "WorkerA", "deepseek", "deepseek-flash"),
                principal(WORKER_B_ID, "WorkerB", "deepseek", "deepseek-flash")));

        int updated = seeder(service, principals, catalog(), config)
                .applyModelIntentToSeededSubjects(owner(), "deepseek");

        assertEquals(1, updated, "only the half-missing default Agent needs a write");
        ArgumentCaptor<AgentPrincipalService.PrincipalSettingsPatch> patch =
                ArgumentCaptor.forClass(AgentPrincipalService.PrincipalSettingsPatch.class);
        verify(service).applyPrincipalSettings(eq(OWNER_ID.toString()), eq(LEAD_ID), patch.capture());
        assertFalse(patch.getValue().defaultModelProviderPresent(),
                "the operator's existing provider is kept");
        assertTrue(patch.getValue().defaultModelNamePresent());
        assertEquals("deepseek-flash", patch.getValue().defaultModelName());
    }

    @Test
    void failsClosedWhenAnExistingModelIsNotInTheCatalog() {
        AgentPrincipalRepository principals = mock(AgentPrincipalRepository.class);
        AgentPrincipalService service = mock(AgentPrincipalService.class);
        ConfigService config = mock(ConfigService.class);
        when(config.instanceValue("agent-config", DEFAULT_AGENT_KEY)).thenReturn(null);
        when(principals.findByCreatedByUserId(OWNER_ID.toString())).thenReturn(List.of(
                principal(LEAD_ID, FirstRunContentSeeder.LEAD_NAME, "deepseek", "not-in-catalog"),
                principal(WORKER_A_ID, "WorkerA", null, null),
                principal(WORKER_B_ID, "WorkerB", null, null)));

        var failure = assertThrows(CpApiException.class, () -> seeder(service, principals,
                catalog(), config).bindSeededAgentsToProvider(owner(), "deepseek"));

        assertEquals("PROVIDER_REQUIRED", failure.getCode(),
                "a non-empty but catalog-unrecognized model must not count as already bound");
        verify(service, never()).applyPrincipalSettings(any(), any(), any());
        verify(config, never()).putLayer(any(), any(), any(), any(), any(), any());
    }

    @Test
    void leavesTheDefaultAgentPointerEmptyWhenNoSeededModelCanResolve() {
        AgentPrincipalRepository principals = mock(AgentPrincipalRepository.class);
        AgentPrincipalService service = mock(AgentPrincipalService.class);
        ConfigService config = mock(ConfigService.class);
        when(config.instanceValue("agent-config", DEFAULT_AGENT_KEY)).thenReturn(null);
        ProviderCatalogService catalog = mock(ProviderCatalogService.class);
        when(catalog.require("deepseek")).thenReturn(JSON.createObjectNode().put("id", "deepseek"));
        when(principals.findByCreatedByUserId(OWNER_ID.toString())).thenReturn(List.of(
                principal(LEAD_ID, FirstRunContentSeeder.LEAD_NAME, null, null),
                principal(WORKER_A_ID, "WorkerA", null, null),
                principal(WORKER_B_ID, "WorkerB", null, null)));

        FirstRunContentSeeder seeder = seeder(service, principals, catalog, config);
        var failure = assertThrows(CpApiException.class,
                () -> seeder.bindSeededAgentsToProvider(owner(), "deepseek"));

        assertEquals("PROVIDER_REQUIRED", failure.getCode(),
                "a provider with no model id must fail closed, not produce a fake binding");
        verify(config, never()).putLayer(eq("instance"), eq("agent-config"),
                any(), any(), any(), any());
    }

    private static User owner() {
        User owner = new User();
        owner.setId(OWNER_ID);
        return owner;
    }

    private static ProviderCatalogService catalog() {
        ProviderCatalogService catalog = mock(ProviderCatalogService.class);
        ObjectNode deepseek = JSON.createObjectNode();
        deepseek.put("id", "deepseek");
        deepseek.put("defaultModel", "deepseek-flash");
        deepseek.putArray("models").add("deepseek-flash").add("deepseek-v4-pro");
        when(catalog.require("deepseek")).thenReturn(deepseek);
        return catalog;
    }

    private static FirstRunContentSeeder seeder(AgentPrincipalService service,
                                                AgentPrincipalRepository principals,
                                                ProviderCatalogService catalog,
                                                ConfigService config) {
        return new FirstRunContentSeeder(null, null, null, null, service, null,
                principals, null, null, null, null, null,
                "jdbc:postgresql://127.0.0.1:1/xihe-unused-only-for-the-postgres-predicate",
                FirstRunContentSeeder.MODE_TRUE, null, catalog, config,
                null, null, null, null, null);
    }

    private static AgentPrincipal principal(UUID id, String name, String provider, String model) {
        AgentPrincipal principal = new AgentPrincipal();
        principal.setId(id);
        principal.setName(name);
        principal.setCreatedByUserId(OWNER_ID.toString());
        principal.setDefaultModelProvider(provider);
        principal.setDefaultModelName(model);
        return principal;
    }
}
