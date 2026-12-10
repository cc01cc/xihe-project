package com.cc01cc.p.xihe.cp.runtime;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.credentials.CredentialEnvelope;
import com.cc01cc.p.xihe.cp.credentials.entity.Credential;
import com.cc01cc.p.xihe.cp.proxy.ProxyExitKind;
import com.cc01cc.p.xihe.cp.proxy.ProxyInstancePolicy;
import com.cc01cc.p.xihe.cp.proxy.ProxyInstancePolicyRepository;
import com.cc01cc.p.xihe.cp.proxy.ProxyPolicyService;
import com.cc01cc.p.xihe.cp.proxy.ProxyRegistryEntry;
import com.cc01cc.p.xihe.cp.proxy.ProxyRegistryService;
import com.cc01cc.p.xihe.cp.proxy.ProxyRegistryRepository;
import com.cc01cc.p.xihe.cp.proxy.ProxyRunFreezeRepository;
import com.cc01cc.p.xihe.cp.proxy.ProxySessionSelectionRepository;
import com.cc01cc.p.xihe.cp.proxy.ProxyWorkspacePolicyRepository;
import com.cc01cc.p.xihe.cp.proxy.SystemProxyResolver;
import com.cc01cc.p.xihe.cp.credentials.repository.CredentialRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * task-1990: the managed Node download is instance-scoped. This suite pins the approved
 * null-context rule: no workspace/session lookup, and a missing instance policy preserves direct.
 */
class NodeDownloadProxyResolverTest {

    private ProxyInstancePolicyRepository instancePolicies;
    private ProxyRegistryRepository registry;
    private CredentialRepository credentials;
    private ProxyRegistryService registryService;
    private CredentialEnvelope envelope;
    private AuditLogger audit;
    private NodeDownloadProxyResolver resolver;

    @BeforeEach
    void setUp() {
        instancePolicies = mock(ProxyInstancePolicyRepository.class);
        registry = mock(ProxyRegistryRepository.class);
        credentials = mock(CredentialRepository.class);
        registryService = mock(ProxyRegistryService.class);
        envelope = mock(CredentialEnvelope.class);
        audit = mock(AuditLogger.class);
        ProxyPolicyService policies = new ProxyPolicyService(registry, instancePolicies,
                mock(ProxyWorkspacePolicyRepository.class),
                mock(ProxySessionSelectionRepository.class),
                mock(ProxyRunFreezeRepository.class), audit);
        resolver = new NodeDownloadProxyResolver(policies, registry, registryService, credentials, envelope,
                new ObjectMapper(), audit, SystemProxyResolver.of(java.util.Map.of()));
    }

    private ProxyInstancePolicy policy(String defaultSelection, boolean allowDirect,
                                       List<String> approved) {
        ProxyInstancePolicy row = new ProxyInstancePolicy();
        row.setExitKind(ProxyExitKind.NODE_DOWNLOAD.wireName());
        row.setDefaultSelection(defaultSelection);
        row.setAllowDirect(allowDirect);
        row.setApprovedProxyKeys(approved);
        return row;
    }

    private ProxyRegistryEntry entry(String key, String protocol, String host, int port) {
        ProxyRegistryEntry row = new ProxyRegistryEntry();
        row.setProxyKey(key);
        row.setProtocol(protocol);
        row.setHost(host);
        row.setPort(port);
        row.setExitKind(ProxyExitKind.NODE_DOWNLOAD.wireName());
        row.setEnabled(true);
        return row;
    }

    @Test
    void missingInstancePolicyIsSystemAndNeverQueriesWorkspaceOrSession() {
        when(instancePolicies.findAll()).thenReturn(List.of());

        NodeDownloadProxyResolver.Decision decision = resolver.resolve();

        assertEquals(NodeDownloadProxyResolver.SOURCE_ENVIRONMENT, decision.source());
        assertTrue(decision.system());
        assertFalse(decision.direct());
        assertNull(decision.proxyKey());
        verify(registry, never()).findByProxyKey(any());
    }

    @Test
    void instanceDirectPolicyIsReportedAsInstanceSource() {
        when(instancePolicies.findAll()).thenReturn(
                List.of(policy("direct", true, List.of())));

        NodeDownloadProxyResolver.Decision decision = resolver.resolve();

        assertEquals(NodeDownloadProxyResolver.SOURCE_INSTANCE, decision.source());
        assertEquals("direct", decision.selection());
        assertTrue(decision.direct());
    }

    @Test
    void instanceProxyPolicyReadsTheRegistryWithoutACredentialValue() {
        when(instancePolicies.findAll()).thenReturn(
                List.of(policy("proxy:corp-out", false, List.of("corp-out"))));
        when(registry.findByProxyKey("corp-out"))
                .thenReturn(Optional.of(entry("corp-out", "http", "proxy.corp.test", 8080)));

        NodeDownloadProxyResolver.Decision decision = resolver.resolve();
        NodeDownloadProxyResolver.View view = resolver.view();

        assertEquals(NodeDownloadProxyResolver.SOURCE_INSTANCE, decision.source());
        assertEquals("corp-out", decision.proxyKey());
        assertEquals("proxy.corp.test:8080", decision.endpoint());
        assertFalse(view.direct());
        assertNull(view.credentialId());
        assertNull(view.configError());
    }

    @Test
    void aBrokenInstanceSelectionFailsClosedButTheSettingsViewShowsWhy() {
        when(instancePolicies.findAll()).thenReturn(
                List.of(policy("proxy:missing", false, List.of("missing"))));
        when(registry.findByProxyKey("missing")).thenReturn(Optional.empty());

        assertEquals(NodeDownloadProxyResolver.NODE_PROXY_CONFIG_INVALID,
                assertThrows(com.cc01cc.p.xihe.cp.config.CpApiException.class,
                        () -> resolver.resolve()).getCode());

        NodeDownloadProxyResolver.View view = resolver.view();
        assertTrue(view.configError().startsWith(
                NodeDownloadProxyResolver.NODE_PROXY_CONFIG_INVALID + ":"));
    }

    @Test
    void credentialIsDecryptedOnlyForTheDownloadDecisionAndNeverExposedInTheView() {
        UUID credentialId = UUID.randomUUID();
        ProxyRegistryEntry row = entry("corp-out", "http", "proxy.corp.test", 8080);
        row.setCredentialId(credentialId);
        Credential credential = new Credential();
        credential.setStatus(Credential.STATUS_ACTIVE);
        when(instancePolicies.findAll()).thenReturn(
                List.of(policy("proxy:corp-out", false, List.of("corp-out"))));
        when(registry.findByProxyKey("corp-out")).thenReturn(Optional.of(row));
        when(credentials.findByIdAndDeletedAtIsNull(credentialId))
                .thenReturn(Optional.of(credential));
        when(envelope.decrypt(credential)).thenReturn(
                "{\"accessKey\":\"proxy-user\",\"secretKey\":\"proxy-secret\"}");

        NodeDownloadProxyResolver.Decision decision = resolver.resolve();
        NodeDownloadProxyResolver.View view = resolver.view();

        assertEquals("proxy-user", decision.username());
        assertEquals("proxy-secret", decision.password());
        assertEquals(credentialId.toString(), view.credentialId());
        assertEquals("proxy.corp.test", view.host());
        assertEquals("proxy:corp-out", view.selection());
    }

    @Test
    void aTokenCredentialCannotBeSmuggledInAsAnonymousProxyAuthentication() {
        UUID credentialId = UUID.randomUUID();
        ProxyRegistryEntry row = entry("corp-out", "http", "proxy.corp.test", 8080);
        row.setCredentialId(credentialId);
        Credential credential = new Credential();
        credential.setStatus(Credential.STATUS_ACTIVE);
        credential.setKind(Credential.KIND_TOKEN);
        when(instancePolicies.findAll()).thenReturn(
                List.of(policy("proxy:corp-out", false, List.of("corp-out"))));
        when(registry.findByProxyKey("corp-out")).thenReturn(Optional.of(row));
        when(credentials.findByIdAndDeletedAtIsNull(credentialId))
                .thenReturn(Optional.of(credential));
        when(envelope.decrypt(credential)).thenReturn("{\"token\":\"bearer-style\"}");

        NodeDownloadProxyResolver.Decision decision = resolver.resolve();

        assertNull(decision.username());
        assertNull(decision.password());
    }
}
