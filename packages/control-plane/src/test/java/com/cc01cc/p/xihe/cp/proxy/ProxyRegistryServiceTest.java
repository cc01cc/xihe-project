package com.cc01cc.p.xihe.cp.proxy;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.credentials.entity.Credential;
import com.cc01cc.p.xihe.cp.credentials.repository.CredentialRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** D-2004 §2: registry CRUD invariants, credential reference only, and the widening rejections. */
class ProxyRegistryServiceTest {

    private ProxyRegistryRepository registry;
    private ProxyInstancePolicyRepository instancePolicies;
    private ProxyWorkspacePolicyRepository workspacePolicies;
    private ProxySessionSelectionRepository sessionSelections;
    private ProxyRunFreezeRepository runFreezes;
    private CredentialRepository credentials;
    private AuditLogger audit;
    private ProxyRegistryService service;

    @BeforeEach
    void setUp() {
        registry = mock(ProxyRegistryRepository.class);
        instancePolicies = mock(ProxyInstancePolicyRepository.class);
        workspacePolicies = mock(ProxyWorkspacePolicyRepository.class);
        sessionSelections = mock(ProxySessionSelectionRepository.class);
        runFreezes = mock(ProxyRunFreezeRepository.class);
        credentials = mock(CredentialRepository.class);
        audit = mock(AuditLogger.class);
        service = new ProxyRegistryService(registry, instancePolicies, workspacePolicies,
                sessionSelections, runFreezes, credentials, audit);
    }

    private static ProxyRegistryService.UpsertRequest request(String key, String credentialId) {
        return new ProxyRegistryService.UpsertRequest(key, key, "https", "proxy.corp.test", 8443,
                credentialId, List.of(".local"), ProxyExitKind.NODE_DOWNLOAD, true);
    }

    @Test
    void createRejectsADuplicateKeyBeforeInsert() {
        when(registry.countByProxyKey("corp-https")).thenReturn(1L);

        CpApiException failure = assertThrows(CpApiException.class,
                () -> service.create("actor", request("corp-https", null)));

        assertEquals(ProxyProblem.PROXY_KEY_CONFLICT, failure.getCode());
        verify(registry, never()).save(any());
    }

    @Test
    void createRejectsSocks5h() {
        ProxyRegistryService.UpsertRequest socksh = new ProxyRegistryService.UpsertRequest(
                "corp-socks", "corp", "socks5h", "proxy.corp.test", 1080, null, List.of(),
                ProxyExitKind.NODE_DOWNLOAD, true);

        CpApiException failure = assertThrows(CpApiException.class,
                () -> service.create("actor", socksh));

        assertEquals("INVALID_REQUEST", failure.getCode());
        assertTrue(failure.getMessage().contains("socks5h"));
    }

    @Test
    void createStoresTheCredentialReferenceAndNeverAValue() {
        UUID credentialId = UUID.randomUUID();
        Credential credential = new Credential();
        credential.setStatus(Credential.STATUS_ACTIVE);
        when(credentials.findByIdAndDeletedAtIsNull(credentialId)).thenReturn(Optional.of(credential));
        when(registry.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        ProxyRegistryService.ProxyView view =
                service.create("actor", request("corp-https", credentialId.toString()));

        assertEquals(credentialId.toString(), view.credentialId());
        assertEquals("unknown", view.healthStatus());
        assertNull(view.healthMessage());
        verify(credentials).findByIdAndDeletedAtIsNull(credentialId);
    }

    @Test
    void createRejectsAnUnknownCredentialAndADisabledOne() {
        UUID missing = UUID.randomUUID();
        when(credentials.findByIdAndDeletedAtIsNull(missing)).thenReturn(Optional.empty());
        CpApiException notFound = assertThrows(CpApiException.class,
                () -> service.create("actor", request("corp-a", missing.toString())));
        assertEquals(ProxyProblem.PROXY_CREDENTIAL_NOT_FOUND, notFound.getCode());

        UUID disabledId = UUID.randomUUID();
        Credential disabled = new Credential();
        disabled.setStatus(Credential.STATUS_DISABLED);
        when(credentials.findByIdAndDeletedAtIsNull(disabledId))
                .thenReturn(Optional.of(disabled));
        CpApiException disabledFailure = assertThrows(CpApiException.class,
                () -> service.create("actor", request("corp-b", disabledId.toString())));
        assertEquals(ProxyProblem.PROXY_CREDENTIAL_UNAVAILABLE, disabledFailure.getCode());
    }

    @Test
    void requireEnabledRejectsAWrongExitKindAndADisabledEntry() {
        ProxyRegistryEntry entry = new ProxyRegistryEntry();
        entry.setProxyKey("corp-https");
        entry.setExitKind(ProxyExitKind.REMOTE_MCP.wireName());
        entry.setEnabled(true);
        when(registry.findByProxyKey("corp-https")).thenReturn(Optional.of(entry));

        CpApiException wrongKind = assertThrows(CpApiException.class,
                () -> service.requireEnabled("corp-https", ProxyExitKind.NODE_DOWNLOAD));
        assertEquals(ProxyProblem.PROXY_OUTSIDE_INSTANCE_BOUNDARY, wrongKind.getCode());

        entry.setExitKind(ProxyExitKind.NODE_DOWNLOAD.wireName());
        entry.setEnabled(false);
        CpApiException disabled = assertThrows(CpApiException.class,
                () -> service.requireEnabled("corp-https", ProxyExitKind.NODE_DOWNLOAD));
        assertEquals(ProxyProblem.PROXY_DISABLED, disabled.getCode());
    }

    @Test
    void deleteRefusesAKeyThatAPolicyOrFrozenRunStillReferences() {
        ProxyRegistryEntry entry = new ProxyRegistryEntry();
        entry.setId(UUID.randomUUID());
        entry.setProxyKey("corp-https");
        when(registry.findByProxyKey("corp-https")).thenReturn(Optional.of(entry));
        ProxyRunFreeze freeze = new ProxyRunFreeze(UUID.randomUUID(), ProxyExitKind.NODE_DOWNLOAD,
                "proxy:corp-https", 2L);
        when(runFreezes.findAll()).thenReturn(List.of(freeze));

        CpApiException inUse = assertThrows(CpApiException.class,
                () -> service.delete("actor", "corp-https"));

        assertEquals(ProxyProblem.PROXY_IN_USE, inUse.getCode());
        verify(registry, never()).delete(any());
    }

    @Test
    void deleteProceedsWhenNoPolicyOrFreezeReferencesTheKey() {
        ProxyRegistryEntry entry = new ProxyRegistryEntry();
        entry.setId(UUID.randomUUID());
        entry.setProxyKey("corp-https");
        when(registry.findByProxyKey("corp-https")).thenReturn(Optional.of(entry));
        when(instancePolicies.findAll()).thenReturn(List.of());
        when(workspacePolicies.findAll()).thenReturn(List.of());
        when(sessionSelections.findAll()).thenReturn(List.of());
        when(runFreezes.findAll()).thenReturn(List.of());

        service.delete("actor", "corp-https");

        verify(registry).delete(entry);
        verify(audit).recordDurableChange(anyString(), any(), anyString(), anyString(),
                anyString(), anyString());
    }

    @Test
    void healthStatusIsRecordedStateNotAProbe() {
        ProxyRegistryEntry entry = new ProxyRegistryEntry();
        entry.setId(UUID.randomUUID());
        entry.setProxyKey("corp-https");
        entry.setRevision(4L);
        when(registry.findByProxyKey("corp-https")).thenReturn(Optional.of(entry));
        when(registry.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        ProxyRegistryService.ProxyView view =
                service.recordHealth("actor", "corp-https", ProxyRegistryEntry.HEALTH_HEALTHY, "ok");

        assertTrue(view.enabled());
        assertEquals(5L, view.revision());
        assertEquals(ProxyRegistryEntry.HEALTH_HEALTHY, view.healthStatus());
        assertFalse(view.noProxy().contains("*"));
        assertTrue(view.healthCheckedAt() != null);
    }

    @Test
    void updateCannotRenameAKeyInPlace() {
        ProxyRegistryEntry entry = new ProxyRegistryEntry();
        entry.setProxyKey("corp-https");
        when(registry.findByProxyKey("corp-https")).thenReturn(Optional.of(entry));

        CpApiException failure = assertThrows(CpApiException.class,
                () -> service.update("actor", "corp-https", request("corp-other", null)));

        assertEquals("INVALID_REQUEST", failure.getCode());
    }
}
