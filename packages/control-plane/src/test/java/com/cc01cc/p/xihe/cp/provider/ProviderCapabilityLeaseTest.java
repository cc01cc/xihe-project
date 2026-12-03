package com.cc01cc.p.xihe.cp.provider;

import com.cc01cc.p.xihe.cp.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.entity.ProviderCredentialLease;
import com.cc01cc.p.xihe.cp.repository.ProviderConnectionModelLimitRepository;
import com.cc01cc.p.xihe.cp.repository.ProviderConnectionRepository;
import com.cc01cc.p.xihe.cp.repository.ProviderCredentialLeaseRepository;
import com.cc01cc.p.xihe.cp.service.ApiRequestTemplateService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ProviderCapabilityLeaseTest {

    @Test
    void redeemUsesEffectiveCapabilityAndCarriesTransportHeaders() {
        var repository = mock(ProviderCredentialLeaseRepository.class);
        var templates = mock(ApiRequestTemplateService.class);
        var catalog = mock(ProviderCatalogService.class);
        var types = mock(ApiInputTypeService.class);
        var profiles = mock(ProviderConnectionProfileService.class);
        var json = new ObjectMapper();
        var service = new ProviderCredentialLeaseService(
                repository, mock(ProviderConnectionRepository.class),
                mock(ProviderConnectionService.class), catalog, types, json,
                mock(ProviderCredentialAccess.class),
                mock(ProviderConnectionModelLimitRepository.class),
                new com.cc01cc.p.xihe.cp.policy.ResourceGovernor(), profiles);
        ReflectionTestUtils.setField(service, "requestTemplates", templates);

        var connection = new ProviderConnection();
        connection.setId(UUID.randomUUID());
        connection.setProviderId("custom-openai-compatible");
        connection.setApiTypeId("openai-chat-completions");
        connection.setApiTypeVersion(1);
        connection.setBaseUrl("https://gateway.example/v1");
        connection.setConnectionKey("custom");
        connection.setRevision(3L);
        connection.setEnabled(true);
        connection.setStatus(ProviderConnection.STATUS_READY);

        var lease = new ProviderCredentialLease();
        lease.setRunId("run");
        lease.setProviderConnectionId(connection.getId().toString());
        lease.setProviderId(connection.getProviderId());
        lease.setModel("magpie/openai/gpt-5");
        lease.setExpiresAt(Instant.now().plusSeconds(60));
        when(repository.findByLeaseHash(anyString())).thenReturn(Optional.of(lease));
        when(templates.lockConnection(connection.getId().toString())).thenReturn(connection);
        when(types.operation("openai-chat-completions", 1)).thenReturn("chat");
        when(catalog.require(connection.getProviderId())).thenReturn(
                json.createObjectNode().put("litellmProvider", "openai"));
        when(catalog.requiresCredential(connection.getProviderId())).thenReturn(false);
        when(catalog.toolsSupported(anyString(), anyString(), anyInt())).thenReturn(false);
        when(catalog.visionSupported(anyString(), anyString(), anyInt())).thenReturn(false);
        when(profiles.capability(connection)).thenReturn(new ProviderCapabilityProfile(
                "openai-chat-tools+connection-override",
                true, true, true, true, false,
                "provider-catalog:custom-openai-compatible:openai-chat-completions@1;manual-probe"));
        when(profiles.transportHeaders(connection)).thenReturn(Map.of("X-Title", "Xihe"));

        var grant = service.redeem(new ProviderCredentialLeaseService.RedeemRequest(
                "lease", "run", connection.getId().toString(),
                connection.getProviderId(), "magpie/openai/gpt-5", 3));

        assertTrue(grant.toolsSupported());
        assertTrue(grant.visionSupported());
        assertEquals(Map.of("X-Title", "Xihe"), grant.transportHeaders());
        org.mockito.Mockito.verify(templates).requireModel(connection, "magpie/openai/gpt-5");
    }
}
