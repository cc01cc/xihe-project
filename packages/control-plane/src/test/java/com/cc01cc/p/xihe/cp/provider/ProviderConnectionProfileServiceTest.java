package com.cc01cc.p.xihe.cp.provider;

import com.cc01cc.p.xihe.cp.egress.OutboundUrlPolicy;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Optional;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ProviderConnectionProfileServiceTest {

    @Test
    void derivesAndPersistsAnExplicitLocalProfile() {
        ProviderConnectionProfileRepository repository =
                mock(ProviderConnectionProfileRepository.class);
        ProviderCatalogService catalog = mock(ProviderCatalogService.class);
        ObjectMapper mapper = new ObjectMapper();
        ObjectNode definition = mapper.createObjectNode();
        definition.put("id", "deepseek");
        when(catalog.require("deepseek")).thenReturn(definition);
        when(repository.findById(any())).thenReturn(Optional.empty());
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        ProviderConnection connection = new ProviderConnection();
        connection.setId(UUID.randomUUID());
        connection.setProviderId("deepseek");
        connection.setApiTypeId("openai-chat-completions");
        connection.setApiTypeVersion(1);
        connection.setBaseUrl("http://127.0.0.1:18080/v1");
        connection.setModelDiscovery("manual");

        ProviderConnectionProfileService service = new ProviderConnectionProfileService(
                repository,
                new ProviderConnectionProfileCodec(mapper),
                catalog,
                new OutboundUrlPolicy("127.0.0.1:18080", true, false));

        ProviderConnectionProfileDocument result = service.persistDerived(connection);

        assertEquals("local", result.endpoint().mode());
        assertEquals(java.util.List.of("127.0.0.1:18080"), result.endpoint().allowlist());
        assertEquals("openai-chat-basic", result.capability().profile());
        assertTrue(result.capability().evidence().contains("provider-catalog"));

        ArgumentCaptor<ProviderConnectionProfileEntity> saved =
                ArgumentCaptor.forClass(ProviderConnectionProfileEntity.class);
        verify(repository).save(saved.capture());
        assertEquals(result, new ProviderConnectionProfileCodec(mapper)
                .decode(saved.getValue().getProfileJson()));
    }

    @Test
    void persistsTransportHeadersAndEvidenceBearingCapabilityOverride() {
        ProviderConnectionProfileRepository repository =
                mock(ProviderConnectionProfileRepository.class);
        ProviderCatalogService catalog = mock(ProviderCatalogService.class);
        ObjectMapper mapper = new ObjectMapper();
        ObjectNode definition = mapper.createObjectNode();
        definition.put("id", "custom-openai-compatible");
        definition.putObject("supports").put("streaming", true);
        when(catalog.require("custom-openai-compatible")).thenReturn(definition);
        when(catalog.toolsSupported(any(), any(), anyInt())).thenReturn(false);
        when(catalog.visionSupported(any(), any(), anyInt())).thenReturn(false);
        when(repository.findById(any())).thenReturn(Optional.empty());
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        ProviderConnection connection = new ProviderConnection();
        connection.setId(UUID.randomUUID());
        connection.setProviderId("custom-openai-compatible");
        connection.setApiTypeId("openai-chat-completions");
        connection.setApiTypeVersion(1);
        connection.setBaseUrl("https://gateway.example/v1");
        connection.setModelDiscovery("auto");

        ProviderConnectionProfileService service = new ProviderConnectionProfileService(
                repository, new ProviderConnectionProfileCodec(mapper), catalog,
                com.cc01cc.p.xihe.cp.egress.TestOutboundUrlPolicies.publicResolver(
                        "gateway.example", false));

        ProviderConnectionProfileDocument result = service.persistDerived(
                connection,
                Map.of("X-Title", "Xihe", "HTTP-Referer", "https://xihe.local"),
                new ProviderConnectionProfileDocument.CapabilityOverrides(
                        true, true, false));

        assertEquals(Map.of("X-Title", "Xihe", "HTTP-Referer", "https://xihe.local"),
                result.transportHeaders());
        assertTrue(result.capability().tools());
        assertTrue(result.capability().profile().endsWith("+connection-override"));
        assertTrue(result.capability().evidence().contains("provider-catalog"));

        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> service.persistDerived(connection, Map.of("Authorization", "Bearer x"), null));
    }
}
