package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.entity.User;
import com.cc01cc.p.xihe.cp.provider.ProviderCatalogService;
import com.cc01cc.p.xihe.cp.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.service.AgentPrincipalService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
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

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void bindsOnlySeededSubjectsAndUsesTheCatalogDefaultModel() {
        AgentPrincipalRepository principals = mock(AgentPrincipalRepository.class);
        AgentPrincipalService service = mock(AgentPrincipalService.class);
        ProviderCatalogService catalog = catalog();
        when(principals.findByCreatedByUserId(OWNER_ID.toString())).thenReturn(List.of(
                principal(LEAD_ID, FirstRunContentSeeder.LEAD_NAME, null, null),
                principal(WORKER_A_ID, "WorkerA", null, null),
                principal(WORKER_B_ID, "WorkerB", null, null),
                principal(UUID.randomUUID(), "OtherAgent", null, null)));

        FirstRunContentSeeder seeder = new FirstRunContentSeeder(null, null, null, null, service,
                principals, null, null, null, null, null,
                "jdbc:postgresql://127.0.0.1:1/xihe-unused-only-for-the-postgres-predicate",
                FirstRunContentSeeder.MODE_TRUE, null, catalog, null,
                null, null, null, null, null);
        int updated = seeder.applyModelIntentToSeededSubjects(owner(), "deepseek");

        assertEquals(3, updated, "Lead/WorkerA/WorkerB are the seed's subject set");
        ArgumentCaptor<AgentPrincipalService.PrincipalSettingsPatch> patches =
                ArgumentCaptor.forClass(AgentPrincipalService.PrincipalSettingsPatch.class);
        verify(service, org.mockito.Mockito.times(3))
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
        ProviderCatalogService catalog = catalog();
        when(principals.findByCreatedByUserId(OWNER_ID.toString())).thenReturn(List.of(
                principal(LEAD_ID, FirstRunContentSeeder.LEAD_NAME, "deepseek", "deepseek-v4-pro"),
                principal(WORKER_A_ID, "WorkerA", "deepseek", "deepseek-flash"),
                principal(WORKER_B_ID, "WorkerB", "deepseek", "deepseek-flash")));

        FirstRunContentSeeder seeder = new FirstRunContentSeeder(null, null, null, null, service,
                principals, null, null, null, null, null,
                "jdbc:postgresql://127.0.0.1:1/xihe-unused-only-for-the-postgres-predicate",
                FirstRunContentSeeder.MODE_TRUE, null, catalog, null,
                null, null, null, null, null);
        assertEquals(0, seeder.applyModelIntentToSeededSubjects(owner(), "deepseek"));
        verify(service, never()).applyPrincipalSettings(any(), any(), any());
    }

    @Test
    void failsWhenTheSeedSubjectsCannotBeResolved() {
        AgentPrincipalRepository principals = mock(AgentPrincipalRepository.class);
        AgentPrincipalService service = mock(AgentPrincipalService.class);
        ProviderCatalogService catalog = catalog();
        when(principals.findByCreatedByUserId(OWNER_ID.toString())).thenReturn(List.of());

        FirstRunContentSeeder seeder = new FirstRunContentSeeder(null, null, null, null, service,
                principals, null, null, null, null, null,
                "jdbc:postgresql://127.0.0.1:1/xihe-unused-only-for-the-postgres-predicate",
                FirstRunContentSeeder.MODE_TRUE, null, catalog, null,
                null, null, null, null, null);
        var failure = assertThrows(CpApiException.class,
                () -> seeder.bindSeededAgentsToProvider(owner(), "deepseek"));
        assertEquals(FirstRunContentSeeder.FIRST_RUN_AGENT_BINDING_FAILED_CODE, failure.getCode());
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
        when(catalog.require("deepseek")).thenReturn(deepseek);
        return catalog;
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
