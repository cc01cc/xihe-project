package com.cc01cc.p.xihe.cp.provider;

import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionAuditRepository;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderCredentialLeaseRepository;
import com.cc01cc.p.xihe.cp.support.TestInstanceIdentity;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

abstract class ProviderConnectionServiceTestSupport {

    final ProviderConnectionRepository repository = mock(ProviderConnectionRepository.class);
    final ProviderConnectionAuditRepository auditRepository = mock(ProviderConnectionAuditRepository.class);
    final ProviderCredentialLeaseRepository leaseRepository = mock(ProviderCredentialLeaseRepository.class);
    final ProviderCatalogService catalog = mock(ProviderCatalogService.class);
    final ApiInputTypeService apiTypes = new ApiInputTypeService(new ObjectMapper());
    final com.cc01cc.p.xihe.cp.credentials.CredentialService credentialService =
            mock(com.cc01cc.p.xihe.cp.credentials.CredentialService.class);
    final ProviderCredentialAccess credentialAccess = mock(ProviderCredentialAccess.class);
    final com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService requestTemplates =
            mock(com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService.class);
    @SuppressWarnings("unchecked")
    final org.springframework.beans.factory.ObjectProvider<com.cc01cc.p.xihe.cp.config.ConfigService> configService =
            mock(org.springframework.beans.factory.ObjectProvider.class);
    final com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionModelLimitRepository modelLimitRepository =
            mock(com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionModelLimitRepository.class);
    final com.cc01cc.p.xihe.cp.policy.RequesterAuthority requesterAuthority =
            mock(com.cc01cc.p.xihe.cp.policy.RequesterAuthority.class);
    // Fixture DNS: the developer machine's proxy resolves the fixture hosts into the
    // 198.18.0.0/15 benchmark range, which the policy blocks unconditionally. These are Mockito
    // tests of the connection service, not egress-policy tests, so the resolver returns public
    // addresses; OutboundUrlPolicyTest remains the place that pins the real classification.
    final com.cc01cc.p.xihe.cp.egress.OutboundUrlPolicy outboundUrlPolicy =
            com.cc01cc.p.xihe.cp.egress.TestOutboundUrlPolicies.publicResolver(
                    "127.0.0.1,api.deepseek.com,evil.example,pair.example,models.example.com", true);
    final com.cc01cc.p.xihe.cp.egress.OutboundHttpExecutor httpExecutor =
            new com.cc01cc.p.xihe.cp.egress.OutboundHttpExecutor();
    final ProviderConnectionProfileService connectionProfiles =
            mock(ProviderConnectionProfileService.class);
    final com.cc01cc.p.xihe.cp.proxy.ProxyPolicyService proxyPolicies =
            mock(com.cc01cc.p.xihe.cp.proxy.ProxyPolicyService.class);
    final ProviderConnectionService service = new ProviderConnectionService(
            repository, auditRepository, leaseRepository, catalog, apiTypes, credentialService,
            credentialAccess, new ObjectMapper(), requestTemplates, configService, modelLimitRepository,
            requesterAuthority, TestInstanceIdentity.mock(), outboundUrlPolicy, httpExecutor,
            connectionProfiles, proxyPolicies);

    @BeforeEach
    void wireLockedConnectionDelegation() {
        org.mockito.Mockito.lenient().when(connectionProfiles.capability(any()))
                .thenReturn(new ProviderCapabilityProfile(
                        "openai-chat-basic", true, true, false, false, false, "test"));
        org.mockito.Mockito.lenient().when(connectionProfiles.transportHeaders(any()))
                .thenReturn(java.util.Map.of());
        org.mockito.Mockito.lenient().when(repository.save(any(ProviderConnection.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        org.mockito.Mockito.lenient().when(repository.saveAndFlush(any(ProviderConnection.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        org.mockito.Mockito.lenient().when(requestTemplates.lockConnection(anyString())).thenAnswer(
                invocation -> repository.findById(UUID.fromString(invocation.getArgument(0))).orElseThrow());
        org.mockito.Mockito.lenient().when(credentialService.create(any(), anyString()))
                .thenAnswer(invocation -> {
                    com.cc01cc.p.xihe.cp.credentials.entity.Credential credential =
                            new com.cc01cc.p.xihe.cp.credentials.entity.Credential();
                    credential.setId(UUID.randomUUID());
                    return credential;
                });
    }

    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }

    void stubCatalogForCreate() {
        ObjectNode definition = new ObjectMapper().createObjectNode();
        definition.put("id", "deepseek");
        definition.put("defaultBaseUrl", "https://api.deepseek.com/v1");
        definition.putObject("credential").put("required", true);
        when(catalog.require("deepseek")).thenReturn(definition);
        when(catalog.supportedPair("deepseek", "openai-chat-completions", 1)).thenReturn(definition);
        when(catalog.requiresCredential("deepseek")).thenReturn(true);
        when(catalog.defaultApiType("deepseek")).thenReturn(
                new ProviderCatalogService.ApiTypeRef("openai-chat-completions", 1, "chat"));
    }

    ProviderConnection connection(String ownerId, String providerId, String label) {
        ProviderConnection connection = new ProviderConnection();
        connection.setId(UUID.randomUUID());
        connection.setOwnerType("USER");
        connection.setOwnerId(ownerId);
        connection.setProviderId(providerId);
        connection.setConnectionKey("conn-" + UUID.randomUUID());
        connection.setApiTypeId("openai-chat-completions");
        connection.setApiTypeVersion(1);
        connection.setLabel(label);
        connection.setEnabled(true);
        connection.setStatus(ProviderConnection.STATUS_READY);
        return connection;
    }

}
