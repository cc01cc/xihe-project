package com.cc01cc.p.xihe.cp.proxy;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * D-2004 §2/§4 acceptance: instance default/boundary, workspace narrowing, session final value,
 * and the Run freeze being write-once. Each rejection asserts its own problem code, so "rejected"
 * cannot hide a silent clamp.
 */
class ProxyPolicyServiceTest {

    private ProxyRegistryRepository registry;
    private ProxyInstancePolicyRepository instancePolicies;
    private ProxyWorkspacePolicyRepository workspacePolicies;
    private ProxySessionSelectionRepository sessionSelections;
    private ProxyRunFreezeRepository runFreezes;
    private AuditLogger audit;
    private ProxyPolicyService service;

    @BeforeEach
    void setUp() {
        registry = mock(ProxyRegistryRepository.class);
        instancePolicies = mock(ProxyInstancePolicyRepository.class);
        workspacePolicies = mock(ProxyWorkspacePolicyRepository.class);
        sessionSelections = mock(ProxySessionSelectionRepository.class);
        runFreezes = mock(ProxyRunFreezeRepository.class);
        audit = mock(AuditLogger.class);
        service = new ProxyPolicyService(registry, instancePolicies, workspacePolicies,
                sessionSelections, runFreezes, audit);
    }

    private ProxyInstancePolicy instanceRow(String exitKind, String defaultSelection,
                                            boolean allowDirect, List<String> approved) {
        ProxyInstancePolicy row = new ProxyInstancePolicy();
        row.setExitKind(exitKind);
        row.setDefaultSelection(defaultSelection);
        row.setAllowDirect(allowDirect);
        row.setApprovedProxyKeys(approved);
        return row;
    }

    private ProxyRegistryEntry enabledEntry(String key, String exitKind) {
        ProxyRegistryEntry entry = new ProxyRegistryEntry();
        entry.setProxyKey(key);
        entry.setExitKind(exitKind);
        entry.setEnabled(true);
        return entry;
    }

    @Test
    void providerConnectionAcceptsSystemWithoutReadingTheRegistryBoundary() {
        ProxySelection selection = service.validateProviderConnectionSelection("system");

        assertTrue(selection.system());
        verify(instancePolicies, never()).findById(anyString());
    }

    @Test
    void instanceWriteRejectsADefaultOutsideTheApprovedSet() {
        ProxyInstancePolicy row = instanceRow("provider_connection", "direct", true, List.of());
        when(instancePolicies.findById("provider_connection")).thenReturn(Optional.of(row));
        when(registry.findByProxyKey("corp-https"))
                .thenReturn(Optional.of(enabledEntry("corp-https", "provider_connection")));

        CpApiException failure = assertThrows(CpApiException.class,
                () -> service.writeInstancePolicy("actor", ProxyExitKind.PROVIDER_CONNECTION,
                        new ProxyPolicyService.InstancePolicyWrite(
                                "proxy:corp-other", List.of("corp-https"), true)));

        assertEquals(ProxyProblem.PROXY_OUTSIDE_INSTANCE_BOUNDARY, failure.getCode());
    }

    @Test
    void instanceWriteRejectsAnUnapprovedDisabledOrMistypedProxy() {
        ProxyInstancePolicy row = instanceRow("provider_connection", "direct", true, List.of());
        when(instancePolicies.findById("provider_connection")).thenReturn(Optional.of(row));
        when(registry.findByProxyKey("corp-https")).thenReturn(Optional.empty());
        when(registry.findByProxyKey("disabled-https")).thenReturn(
                Optional.of(disabledEntry("disabled-https")));
        when(registry.findByProxyKey("remote-only")).thenReturn(
                Optional.of(enabledEntry("remote-only", "remote_mcp")));

        assertTrue(assertThrows(CpApiException.class, () -> service.writeInstancePolicy(
                "actor", ProxyExitKind.PROVIDER_CONNECTION,
                new ProxyPolicyService.InstancePolicyWrite("direct", List.of("corp-https"), true))
        ).getCode().equals(ProxyProblem.PROXY_OUTSIDE_INSTANCE_BOUNDARY));
        assertTrue(assertThrows(CpApiException.class, () -> service.writeInstancePolicy(
                "actor", ProxyExitKind.PROVIDER_CONNECTION,
                new ProxyPolicyService.InstancePolicyWrite("direct", List.of("disabled-https"), true))
        ).getCode().equals(ProxyProblem.PROXY_OUTSIDE_INSTANCE_BOUNDARY));
        assertTrue(assertThrows(CpApiException.class, () -> service.writeInstancePolicy(
                "actor", ProxyExitKind.PROVIDER_CONNECTION,
                new ProxyPolicyService.InstancePolicyWrite("direct", List.of("remote-only"), true))
        ).getCode().equals(ProxyProblem.PROXY_OUTSIDE_INSTANCE_BOUNDARY));
    }

    private ProxyRegistryEntry disabledEntry(String key) {
        ProxyRegistryEntry entry = enabledEntry(key, "provider_connection");
        entry.setEnabled(false);
        return entry;
    }

    @Test
    void instanceWriteRejectsDirectDefaultWhenTheBoundaryDisallowsIt() {
        ProxyInstancePolicy row = instanceRow("provider_connection", "proxy:corp-https", false,
                List.of("corp-https"));
        when(instancePolicies.findById("provider_connection")).thenReturn(Optional.of(row));
        when(registry.findByProxyKey("corp-https"))
                .thenReturn(Optional.of(enabledEntry("corp-https", "provider_connection")));

        CpApiException failure = assertThrows(CpApiException.class,
                () -> service.writeInstancePolicy("actor", ProxyExitKind.PROVIDER_CONNECTION,
                        new ProxyPolicyService.InstancePolicyWrite("direct", List.of("corp-https"), false)));

        assertEquals(ProxyProblem.PROXY_DIRECT_FORBIDDEN, failure.getCode());
    }

    @Test
    void instanceWriteRejectsBoundaryWithNoDirectAndNoProxy() {
        ProxyInstancePolicy row = instanceRow("provider_connection", "direct", true, List.of());
        when(instancePolicies.findById("provider_connection")).thenReturn(Optional.of(row));

        CpApiException failure = assertThrows(CpApiException.class,
                () -> service.writeInstancePolicy("actor", ProxyExitKind.PROVIDER_CONNECTION,
                        new ProxyPolicyService.InstancePolicyWrite("direct", List.of(), false)));

        assertEquals(ProxyProblem.PROXY_OUTSIDE_INSTANCE_BOUNDARY, failure.getCode());
    }

    @Test
    void workspaceWriteCanInheritButCannotWiden() {
        ProxyInstancePolicy row = instanceRow("provider_connection", "proxy:corp-https", false,
                List.of("corp-https"));
        when(instancePolicies.findById("provider_connection")).thenReturn(Optional.of(row));
        when(registry.findByProxyKey("corp-https"))
                .thenReturn(Optional.of(enabledEntry("corp-https", "provider_connection")));
        when(registry.findByProxyKey("corp-other")).thenReturn(Optional.empty());
        UUID workspaceId = UUID.randomUUID();
        when(workspacePolicies.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        CpApiException directWiden = assertThrows(CpApiException.class,
                () -> service.writeWorkspacePolicy("actor", workspaceId,
                        ProxyExitKind.PROVIDER_CONNECTION, "direct"));
        assertEquals(ProxyProblem.PROXY_WORKSPACE_WIDENS_BOUNDARY, directWiden.getCode());

        CpApiException unapproved = assertThrows(CpApiException.class,
                () -> service.writeWorkspacePolicy("actor", workspaceId,
                        ProxyExitKind.PROVIDER_CONNECTION, "proxy:corp-other"));
        assertEquals(ProxyProblem.PROXY_OUTSIDE_INSTANCE_BOUNDARY, unapproved.getCode());

        ProxyPolicyService.WorkspacePolicyView inherited =
                service.writeWorkspacePolicy("actor", workspaceId,
                        ProxyExitKind.PROVIDER_CONNECTION, null);
        assertEquals(null, inherited.selection());
    }

    @Test
    void sessionWriteStoresFinalValueOrRejectsOutsideTheBoundary() {
        ProxyInstancePolicy row = instanceRow("remote_mcp", "proxy:corp-https", false,
                List.of("corp-https"));
        when(instancePolicies.findById("remote_mcp")).thenReturn(Optional.of(row));
        when(registry.findByProxyKey("corp-https"))
                .thenReturn(Optional.of(enabledEntry("corp-https", "remote_mcp")));
        when(sessionSelections.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
        UUID sessionId = UUID.randomUUID();

        CpApiException outside = assertThrows(CpApiException.class,
                () -> service.writeSessionSelection("actor", sessionId,
                        ProxyExitKind.REMOTE_MCP, "proxy:corp-other", true));
        assertEquals(ProxyProblem.PROXY_SESSION_OUTSIDE_BOUNDARY, outside.getCode());

        ProxyPolicyService.SessionSelectionView stored =
                service.writeSessionSelection("actor", sessionId, ProxyExitKind.REMOTE_MCP,
                        "proxy:corp-https", true).orElseThrow();
        assertEquals("proxy:corp-https", stored.selection());
    }

    @Test
    void sessionOverrideIsRejectedWhenTheHardBoundaryForbidsIt() {
        ProxyInstancePolicy row = instanceRow("node_download", "direct", true, List.of());
        when(instancePolicies.findById("node_download")).thenReturn(Optional.of(row));

        CpApiException failure = assertThrows(CpApiException.class,
                () -> service.writeSessionSelection("actor", UUID.randomUUID(),
                        ProxyExitKind.NODE_DOWNLOAD, "direct", false));

        assertEquals(ProxyProblem.PROXY_SESSION_OVERRIDE_FORBIDDEN, failure.getCode());
        verify(sessionSelections, never()).save(any());
    }

    @Test
    void resolveReturnsTheLayerThatSuppliedTheValue() {
        ProxyInstancePolicy row = instanceRow("provider_connection", "proxy:corp-https", true,
                List.of("corp-https"));
        when(instancePolicies.findById("provider_connection")).thenReturn(Optional.of(row));
        UUID workspaceId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        ProxyWorkspacePolicy workspaceRow = new ProxyWorkspacePolicy(workspaceId,
                ProxyExitKind.PROVIDER_CONNECTION);
        workspaceRow.setSelection("direct");
        when(workspacePolicies.findById(new ProxyWorkspacePolicy.ProxyWorkspacePolicyId(
                workspaceId, "provider_connection"))).thenReturn(Optional.of(workspaceRow));
        when(sessionSelections.findById(new ProxySessionSelection.ProxySessionSelectionId(
                sessionId, "provider_connection"))).thenReturn(Optional.empty());

        ProxyPolicyService.ResolvedView resolved = service.resolve(
                workspaceId, sessionId, ProxyExitKind.PROVIDER_CONNECTION);

        assertEquals("direct", resolved.selection());
        assertEquals("workspace", resolved.source());
        assertTrue(resolved.direct());
    }

    @Test
    void freezeIsWriteOnceAndNeverReResolvesAfterARegistryEdit() {
        ProxyInstancePolicy row = instanceRow("node_download", "direct", true, List.of());
        when(instancePolicies.findById("node_download")).thenReturn(Optional.of(row));
        UUID runId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        when(runFreezes.existsById(new ProxyRunFreeze.ProxyRunFreezeId(
                runId, "node_download"))).thenReturn(false);
        when(runFreezes.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        ProxyPolicyService.FreezeView frozen = service.freezeRun("actor", runId, workspaceId,
                sessionId, ProxyExitKind.NODE_DOWNLOAD);
        assertEquals("direct", frozen.selection());

        when(runFreezes.existsById(new ProxyRunFreeze.ProxyRunFreezeId(
                runId, "node_download"))).thenReturn(true);
        CpApiException failure = assertThrows(CpApiException.class,
                () -> service.freezeRun("actor", runId, workspaceId, sessionId,
                        ProxyExitKind.NODE_DOWNLOAD));
        assertEquals(ProxyProblem.PROXY_RUN_FREEZE_IMMUTABLE, failure.getCode());
        verify(runFreezes, never()).deleteById(any());
    }

    @Test
    void continuationFreezeCopiesTheParentInsteadOfResolvingLivePolicy() {
        UUID parentRunId = UUID.randomUUID();
        UUID childRunId = UUID.randomUUID();
        ProxyRunFreeze parent = new ProxyRunFreeze(parentRunId,
                ProxyExitKind.PROVIDER_CONNECTION, "proxy:corp-https", 42L);
        when(runFreezes.existsById(new ProxyRunFreeze.ProxyRunFreezeId(
                childRunId, "provider_connection"))).thenReturn(false);
        when(runFreezes.findById(new ProxyRunFreeze.ProxyRunFreezeId(
                parentRunId, "provider_connection"))).thenReturn(Optional.of(parent));
        when(runFreezes.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        ProxyPolicyService.FreezeView inherited = service.inheritRunFreeze("actor", childRunId,
                parentRunId, UUID.randomUUID(), ProxyExitKind.PROVIDER_CONNECTION);

        assertEquals("proxy:corp-https", inherited.selection());
        assertEquals(42L, inherited.registryRevision());
        verify(instancePolicies, never()).findById(anyString());
        verify(registry, never()).findByExitKindOrderByProxyKeyAsc(anyString());
    }

    @Test
    void continuationFreezeFailsWhenTheParentHasNoFrozenSelection() {
        UUID parentRunId = UUID.randomUUID();
        UUID childRunId = UUID.randomUUID();
        when(runFreezes.existsById(new ProxyRunFreeze.ProxyRunFreezeId(
                childRunId, "provider_connection"))).thenReturn(false);
        when(runFreezes.findById(new ProxyRunFreeze.ProxyRunFreezeId(
                parentRunId, "provider_connection"))).thenReturn(Optional.empty());

        CpApiException failure = assertThrows(CpApiException.class,
                () -> service.inheritRunFreeze("actor", childRunId, parentRunId,
                        UUID.randomUUID(), ProxyExitKind.PROVIDER_CONNECTION));

        assertEquals(ProxyProblem.PROXY_RUN_FREEZE_MISSING, failure.getCode());
        verify(runFreezes, never()).save(any());
    }

    @Test
    void aMissingInstanceRowIsAConfiguredBoundaryProblemNotADirectFallback() {
        when(instancePolicies.findById(anyString())).thenReturn(Optional.empty());

        CpApiException failure = assertThrows(CpApiException.class,
                () -> service.resolve(UUID.randomUUID(), UUID.randomUUID(),
                        ProxyExitKind.PROVIDER_CONNECTION));

        assertEquals(ProxyProblem.PROXY_OUTSIDE_INSTANCE_BOUNDARY, failure.getCode());
    }
}
