package com.cc01cc.p.xihe.cp.provider;

import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.egress.OutboundUrlPolicy;
import com.cc01cc.p.xihe.cp.entity.ProviderConnection;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ProviderModelDescriptorServiceTest {

    private static final UUID USER = UUID.randomUUID();
    private static final UUID WORKSPACE = UUID.randomUUID();

    @Test
    void crossOriginDiscoveryDoesNotCarryCredential() throws Exception {
        List<String> authorization = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/models", exchange -> {
            authorization.add(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] body = "{\"data\":[{\"id\":\"m1\"}]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            ProviderConnection connection = connection(
                    "http://127.0.0.1:1/v1",
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/models");
            Harness harness = harness(connection, true);
            when(harness.credentials.decryptForUse(
                    connection.getCredentialId(), USER.toString(), WORKSPACE.toString()))
                    .thenReturn("sk-secret");

            Map<String, Object> result = harness.service.scopedModelCatalog(
                    USER.toString(), WORKSPACE.toString());

            Map<?, ?> provider = (Map<?, ?>) ((Map<?, ?>) result.get("providers"))
                    .get(connection.getId().toString());
            assertEquals("ready", provider.get("status"));
            assertEquals(1, authorization.size());
            assertNull(authorization.get(0));
            verify(harness.credentials, never()).decryptForUse(any(), any(), any());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void sameOriginDiscoveryCarriesCredential() throws Exception {
        List<String> authorization = new CopyOnWriteArrayList<>();
        List<String> titles = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/models", exchange -> {
            authorization.add(exchange.getRequestHeaders().getFirst("Authorization"));
            titles.add(exchange.getRequestHeaders().getFirst("X-Title"));
            byte[] body = "{\"data\":[{\"id\":\"m1\"}]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            ProviderConnection connection = connection(base, null);
            Harness harness = harness(connection, true);
            when(harness.credentials.decryptForUse(
                    connection.getCredentialId(), USER.toString(), WORKSPACE.toString()))
                    .thenReturn("sk-secret");

            harness.service.scopedModelCatalog(USER.toString(), WORKSPACE.toString());

            assertEquals(List.of("Bearer sk-secret"), authorization);
            assertEquals(List.of("Xihe"), titles);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void remoteDiscoveryPreservesModelMetadata() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/models", exchange -> {
            byte[] body = """
                    {"data":[{"id":"m1","display_name":"Model One","context_length":131072,
                    "max_completion_tokens":8192,"reasoning":true,
                    "input_modalities":["text","image"]}]}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            ProviderConnection connection = connection(base, null);
            Harness harness = harness(connection, true);
            when(harness.credentials.decryptForUse(
                    connection.getCredentialId(), USER.toString(), WORKSPACE.toString()))
                    .thenReturn("sk-secret");

            Map<String, Object> result = harness.service.scopedModelCatalog(
                    USER.toString(), WORKSPACE.toString());

            Map<?, ?> provider = (Map<?, ?>) ((Map<?, ?>) result.get("providers"))
                    .get(connection.getId().toString());
            Map<?, ?> model = (Map<?, ?>) ((List<?>) provider.get("models")).getFirst();
            assertEquals("Model One", model.get("displayName"));
            assertEquals(131072L, model.get("contextWindow"));
            assertEquals(8192L, model.get("maxOutputTokens"));
            assertEquals(true, model.get("reasoning"));
            assertEquals(List.of("text", "image"), model.get("modalities"));
            assertEquals(false, ((Map<?, ?>) model.get("capabilities")).get("tools"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void autoDiscoveryFallsBackToManualModels() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/models", exchange -> {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            ProviderConnection connection = connection(base, null);
            connection.setModelDiscovery("auto");
            connection.setManualModels("[\"local-model\"]");
            connection.setCredentialId(null);
            Harness harness = harness(connection, true);
            when(harness.catalog.requiresCredential("deepseek")).thenReturn(false);

            Map<String, Object> result = harness.service.scopedModelCatalog(
                    USER.toString(), WORKSPACE.toString());

            Map<?, ?> provider = (Map<?, ?>) ((Map<?, ?>) result.get("providers"))
                    .get(connection.getId().toString());
            assertEquals("ready", provider.get("status"));
            Map<?, ?> model = (Map<?, ?>) ((List<?>) provider.get("models")).getFirst();
            assertEquals("local-model", model.get("name"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void catalogCacheIsReusedAndExplicitRefreshBypassesIt() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/models", exchange -> {
            requests.incrementAndGet();
            byte[] body = "{\"data\":[{\"id\":\"m1\"}]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            ProviderConnection connection = connection(base, null);
            Harness harness = harness(connection, true);
            when(harness.credentials.decryptForUse(
                    connection.getCredentialId(), USER.toString(), WORKSPACE.toString()))
                    .thenReturn("sk-secret");

            harness.service.scopedModelCatalog(USER.toString(), WORKSPACE.toString());
            harness.service.scopedModelCatalog(USER.toString(), WORKSPACE.toString());
            assertEquals(1, requests.get());

            harness.service.scopedModelCatalog(USER.toString(), WORKSPACE.toString(), true);
            assertEquals(2, requests.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void privateBaseUrlIsRejectedBeforeProviderEgress() {
        ProviderConnection connection = connection("https://10.0.0.1/v1", null);
        connection.setCredentialId(null);
        Harness harness = harness(connection, false);
        when(harness.catalog.requiresCredential("deepseek")).thenReturn(false);

        Map<String, Object> result = harness.service.scopedModelCatalog(
                USER.toString(), WORKSPACE.toString());

        Map<?, ?> provider = (Map<?, ?>) ((Map<?, ?>) result.get("providers"))
                .get(connection.getId().toString());
        assertEquals("unreachable", provider.get("status"));
        assertEquals("LLM_PROVIDER_UNREACHABLE", provider.get("reasonCode"));
    }

    private static Harness harness(ProviderConnection connection, boolean allowLoopback) {
        ProviderConnectionService connections = mock(ProviderConnectionService.class);
        ProviderCredentialAccess credentials = mock(ProviderCredentialAccess.class);
        ProviderCatalogService catalog = mock(ProviderCatalogService.class);
        ConfigService configs = mock(ConfigService.class);
        ObjectMapper mapper = new ObjectMapper();
        when(connections.listVisibleEntities()).thenReturn(List.of(connection));
        ObjectNode definition = mapper.createObjectNode();
        definition.put("id", "deepseek");
        definition.put("displayName", "DeepSeek");
        definition.putObject("credential").put("required", true);
        when(catalog.require("deepseek")).thenReturn(definition);
        when(catalog.requiresCredential("deepseek")).thenReturn(true);
        when(configs.effective(ConfigService.MODEL_CONFIG_DOMAIN, USER, WORKSPACE))
                .thenReturn(new ConfigService.EffectiveConfig(
                        "model-config", "rev-1736", "test", Map.of()));
        ProviderConnectionProfileService profiles = mock(ProviderConnectionProfileService.class);
        when(profiles.capability(any())).thenReturn(
                new ProviderCapabilityProfile(
                        "openai-chat-basic", true, false, false, false, false, "test"));
        when(profiles.transportHeaders(any())).thenReturn(Map.of("X-Title", "Xihe"));
        ProviderModelDescriptorService service = new ProviderModelDescriptorService(
                connections, credentials, catalog, new ApiInputTypeService(mapper),
                new OutboundUrlPolicy("127.0.0.1", allowLoopback), configs, mapper,
                new com.cc01cc.p.xihe.cp.egress.OutboundHttpExecutor(), profiles,
                new ProviderModelCatalogCache());
        return new Harness(service, credentials, catalog);
    }

    private static ProviderConnection connection(String baseUrl, String discoveryUrl) {
        ProviderConnection connection = new ProviderConnection();
        connection.setId(UUID.randomUUID());
        connection.setOwnerType(ProviderConnection.OWNER_USER);
        connection.setOwnerId(USER.toString());
        connection.setProviderId("deepseek");
        connection.setConnectionKey("default");
        connection.setApiTypeId("openai-chat-completions");
        connection.setApiTypeVersion(1);
        connection.setLabel("DeepSeek");
        connection.setBaseUrl(baseUrl);
        connection.setEnabled(true);
        connection.setStatus(ProviderConnection.STATUS_READY);
        connection.setModelDiscovery("remote-models");
        connection.setModelDiscoveryUrl(discoveryUrl);
        connection.setCredentialId(UUID.randomUUID());
        connection.setRevision(1L);
        return connection;
    }

    private record Harness(ProviderModelDescriptorService service,
                           ProviderCredentialAccess credentials,
                           ProviderCatalogService catalog) {
    }
}
