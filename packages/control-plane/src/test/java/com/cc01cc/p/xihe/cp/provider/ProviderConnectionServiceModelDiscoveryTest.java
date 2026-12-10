package com.cc01cc.p.xihe.cp.provider;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import tools.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ProviderConnectionServiceModelDiscoveryTest extends ProviderConnectionServiceTestSupport {

    private ProviderConnectionService.ConnectionInput modelUrlInput(
            String modelDiscovery, String modelDiscoveryUrl) {
        return new ProviderConnectionService.ConnectionInput(
                "deepseek", "Model URL", "USER", "sk-test-key", "https://api.deepseek.com/v1",
                modelDiscovery, List.of(), null, "model-url", null, null, null, null, null, null,
                modelDiscoveryUrl);
    }

    @Test
    void createStoresModelDiscoveryUrlAndFlagsCrossOrigin() {
        TenantContext.setUserId("user-1");
        stubCatalogForCreate();
        when(repository.findByOwnerTypeAndOwnerIdAndProviderIdAndConnectionKey(
                "USER", "user-1", "deepseek", "model-url")).thenReturn(Optional.empty());
        when(repository.findByOwnerTypeAndOwnerIdAndProviderId(
                "USER", "user-1", "deepseek")).thenReturn(List.of());

        ProviderConnection created = service.create(
                modelUrlInput("remote-models", "https://models.example.com/list"));

        assertEquals("https://models.example.com/list", created.getModelDiscoveryUrl());
        var view = service.view(created);
        assertEquals("https://models.example.com/list", view.modelDiscoveryUrl());
        assertTrue(view.modelDiscoveryUrlCrossOrigin());
        assertNull(view.modelDiscoveryUrlIgnoredReason());
    }

    @Test
    void createSameOriginModelDiscoveryUrlIsNotCrossOrigin() {
        TenantContext.setUserId("user-1");
        stubCatalogForCreate();
        when(repository.findByOwnerTypeAndOwnerIdAndProviderIdAndConnectionKey(
                "USER", "user-1", "deepseek", "model-url")).thenReturn(Optional.empty());
        when(repository.findByOwnerTypeAndOwnerIdAndProviderId(
                "USER", "user-1", "deepseek")).thenReturn(List.of());

        ProviderConnection created = service.create(
                modelUrlInput("remote-models", "https://api.deepseek.com/models"));

        assertFalse(service.view(created).modelDiscoveryUrlCrossOrigin());
    }

    @Test
    void createAcceptsAutoDiscoveryWithModelUrl() {
        TenantContext.setUserId("user-1");
        stubCatalogForCreate();
        when(repository.findByOwnerTypeAndOwnerIdAndProviderIdAndConnectionKey(
                "USER", "user-1", "deepseek", "model-url")).thenReturn(Optional.empty());
        when(repository.findByOwnerTypeAndOwnerIdAndProviderId(
                "USER", "user-1", "deepseek")).thenReturn(List.of());

        ProviderConnection created = service.create(
                modelUrlInput("auto", "https://models.example.com/list"));

        assertEquals("auto", created.getModelDiscovery());
        assertEquals("https://models.example.com/list", created.getModelDiscoveryUrl());
        assertNull(created.getModelDiscoveryUrlIgnoredReason());
    }

    @Test
    void createRejectsNonHttpModelDiscoveryUrlWithFieldName() {
        TenantContext.setUserId("user-1");
        stubCatalogForCreate();
        when(repository.findByOwnerTypeAndOwnerIdAndProviderIdAndConnectionKey(
                "USER", "user-1", "deepseek", "model-url")).thenReturn(Optional.empty());

        ProviderConnectionService.ModelDiscoveryUrlInvalidException error = assertThrows(
                ProviderConnectionService.ModelDiscoveryUrlInvalidException.class,
                () -> service.create(modelUrlInput("remote-models", "ftp://files.example/list")));

        assertTrue(error.getMessage().contains("modelDiscoveryUrl"));
        assertTrue(error.getMessage().contains("http"));
    }

    @Test
    void createRejectsUnapprovedModelDiscoveryHost() {
        TenantContext.setUserId("user-1");
        stubCatalogForCreate();
        when(repository.findByOwnerTypeAndOwnerIdAndProviderIdAndConnectionKey(
                "USER", "user-1", "deepseek", "model-url")).thenReturn(Optional.empty());

        ProviderConnectionService.ModelDiscoveryUrlInvalidException error = assertThrows(
                ProviderConnectionService.ModelDiscoveryUrlInvalidException.class,
                () -> service.create(
                        modelUrlInput("remote-models", "https://not-approved.example/list")));

        assertTrue(error.getMessage().contains("allowlist"));
    }

    @Test
    void createIgnoresModelDiscoveryUrlOutsideRemoteModeAndEchoesReason() {
        TenantContext.setUserId("user-1");
        stubCatalogForCreate();
        when(repository.findByOwnerTypeAndOwnerIdAndProviderIdAndConnectionKey(
                "USER", "user-1", "deepseek", "model-url")).thenReturn(Optional.empty());
        when(repository.findByOwnerTypeAndOwnerIdAndProviderId(
                "USER", "user-1", "deepseek")).thenReturn(List.of());

        ProviderConnection created = service.create(
                modelUrlInput("manual", "not-a-url"));

        assertNull(created.getModelDiscoveryUrl());
        var view = service.view(created);
        assertNull(view.modelDiscoveryUrl());
        assertFalse(view.modelDiscoveryUrlCrossOrigin());
        assertNotNull(view.modelDiscoveryUrlIgnoredReason());
        assertTrue(view.modelDiscoveryUrlIgnoredReason().contains("remote-models"));
    }

    @Test
    void updateSetsAndClearsModelDiscoveryUrl() {
        TenantContext.setUserId("user-1");
        ProviderConnection connection = connection("user-1", "deepseek", "Model URL");
        connection.setBaseUrl("https://api.deepseek.com/v1");
        connection.setModelDiscovery("remote-models");
        when(repository.findById(connection.getId())).thenReturn(Optional.of(connection));

        ProviderConnection saved = service.update(connection.getId().toString(),
                new ProviderConnectionService.ConnectionInput(
                        null, null, null, null, null, "remote-models", null, null, null, null,
                        null, null, null, null, null, "https://models.example.com/list"));

        assertEquals("https://models.example.com/list", saved.getModelDiscoveryUrl());
        assertTrue(service.view(saved).modelDiscoveryUrlCrossOrigin());

        ProviderConnection cleared = service.update(connection.getId().toString(),
                new ProviderConnectionService.ConnectionInput(
                        null, null, null, null, null, "remote-models", null, null, null, null,
                        null, null, null, null, null, ""));

        assertNull(cleared.getModelDiscoveryUrl());
    }

    @Test
    void updateOutsideRemoteModeEchoesIgnoredReason() {
        TenantContext.setUserId("user-1");
        ProviderConnection connection = connection("user-1", "deepseek", "Model URL");
        connection.setBaseUrl("https://api.deepseek.com/v1");
        connection.setModelDiscovery("remote-models");
        connection.setModelDiscoveryUrl("https://models.example.com/list");
        when(repository.findById(connection.getId())).thenReturn(Optional.of(connection));

        ProviderConnection saved = service.update(connection.getId().toString(),
                new ProviderConnectionService.ConnectionInput(
                        null, null, null, null, null, "manual", null, null, null, null,
                        null, null, null, null, null, "https://other.example.com/list"));

        assertEquals("manual", saved.getModelDiscovery());
        assertEquals("https://models.example.com/list", saved.getModelDiscoveryUrl());
        assertNotNull(service.view(saved).modelDiscoveryUrlIgnoredReason());
        assertFalse(service.view(saved).modelDiscoveryUrlCrossOrigin());
    }

    @Test
    void verifyUsesCustomModelDiscoveryUrlOnlyInRemoteMode() throws Exception {
        var paths = new java.util.concurrent.CopyOnWriteArrayList<String>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            paths.add(exchange.getRequestURI().getPath());
            byte[] body = "{\"data\":[{\"id\":\"m1\"}]}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        try {
            TenantContext.setUserId("user-1");
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            ProviderConnection connection = connection("user-1", "deepseek", "Model URL");
            connection.setBaseUrl(base);
            connection.setModelDiscovery("remote-models");
            connection.setModelDiscoveryUrl(
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/custom/models");
            when(repository.findById(connection.getId())).thenReturn(Optional.of(connection));

            ProviderConnection verified = service.verify(connection.getId().toString());

            assertEquals(ProviderConnection.STATUS_READY, verified.getStatus());
            assertEquals(List.of("/custom/models"), paths);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void verifyDoesNotSendCredentialToCrossOriginDiscovery() throws Exception {
        var authHeaders = new java.util.concurrent.CopyOnWriteArrayList<String>();
        HttpServer discovery = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        discovery.createContext("/", exchange -> {
            authHeaders.add(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] body = "{\"data\":[{\"id\":\"m1\"}]}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        discovery.start();
        try {
            TenantContext.setUserId("user-1");
            ProviderConnection connection = connection("user-1", "deepseek", "Cross-origin discovery");
            connection.setBaseUrl("https://api.deepseek.com/v1");
            connection.setModelDiscovery("remote-models");
            connection.setModelDiscoveryUrl(
                    "http://127.0.0.1:" + discovery.getAddress().getPort() + "/models");
            connection.setCredentialId(java.util.UUID.randomUUID());
            when(repository.findById(connection.getId())).thenReturn(Optional.of(connection));
            when(credentialAccess.decryptForUse(any(), any(), any())).thenReturn("sk-secret");

            ProviderConnection verified = service.verify(connection.getId().toString());

            assertEquals(ProviderConnection.STATUS_READY, verified.getStatus());
            assertEquals(1, authHeaders.size());
            assertNull(authHeaders.get(0));
            verify(credentialAccess, never()).decryptForUse(any(), any(), any());
        } finally {
            discovery.stop(0);
        }
    }

    @Test
    void createRejectsPrivateBaseUrl() {
        TenantContext.setUserId("user-1");
        stubCatalogForCreate();
        when(repository.findByOwnerTypeAndOwnerIdAndProviderIdAndConnectionKey(
                "USER", "user-1", "deepseek", "private")).thenReturn(Optional.empty());

        IllegalArgumentException error = assertThrows(
                IllegalArgumentException.class,
                () -> service.create(new ProviderConnectionService.ConnectionInput(
                        "deepseek", "Private", "USER", "sk-test-key", "https://10.0.0.1/v1",
                        "manual", List.of("m1"), null, "private")));

        assertTrue(error.getMessage().contains("private"));
    }

    @Test
    void workspaceWriterCannotMoveSharedConnectionToAnotherOrigin() {
        TenantContext.setUserId("user-1");
        TenantContext.setWorkspaceId("workspace-1");
        TenantContext.setWorkspaceRole("EDITOR");
        ProviderConnection connection = connection("workspace-1", "deepseek", "Shared");
        connection.setOwnerType(ProviderConnection.OWNER_WORKSPACE);
        connection.setBaseUrl("https://api.deepseek.com/v1");
        when(repository.findById(connection.getId())).thenReturn(Optional.of(connection));
        var pair = new ObjectMapper().createObjectNode();
        pair.put("defaultBaseUrl", "https://api.deepseek.com/v1");
        when(catalog.supportedPair("deepseek", "openai-chat-completions", 1)).thenReturn(pair);

        CpApiException error = assertThrows(CpApiException.class,
                () -> service.update(connection.getId().toString(),
                        new ProviderConnectionService.ConnectionInput(
                                null, null, null, null, "https://evil.example/v1",
                                null, null, null, null)));

        assertEquals(403, error.getStatus().value());
        assertTrue(error.getMessage().contains("instance administrator"));
    }

    @Test
    void workspaceWriterCannotMoveDiscoveryUrlToAnotherOrigin() {
        TenantContext.setUserId("user-1");
        TenantContext.setWorkspaceId("workspace-1");
        TenantContext.setWorkspaceRole("EDITOR");
        ProviderConnection connection = connection("workspace-1", "deepseek", "Shared");
        connection.setOwnerType(ProviderConnection.OWNER_WORKSPACE);
        connection.setOwnerId("workspace-1");
        connection.setBaseUrl("https://api.deepseek.com/v1");
        connection.setModelDiscovery("remote-models");
        connection.setModelDiscoveryUrl("https://api.deepseek.com/models");
        when(repository.findById(connection.getId())).thenReturn(Optional.of(connection));

        CpApiException error = assertThrows(CpApiException.class,
                () -> service.update(connection.getId().toString(),
                        new ProviderConnectionService.ConnectionInput(
                                null, null, null, null, null, null, null, null, null, null,
                                null, null, null, null, null,
                                "https://models.example.com/list")));

        assertEquals(403, error.getStatus().value());
        assertTrue(error.getMessage().contains("instance administrator"));
    }

    @Test
    void baseUrlOriginChangeInvalidatesPreviousVerification() {
        TenantContext.setUserId("user-1");
        ProviderConnection connection = connection("user-1", "deepseek", "Personal");
        connection.setBaseUrl("https://api.deepseek.com/v1");
        connection.setStatus(ProviderConnection.STATUS_READY);
        connection.setLastVerifiedAt(java.time.Instant.parse("2026-12-01T00:00:00Z"));
        long revision = connection.getRevision();
        when(repository.findById(connection.getId())).thenReturn(Optional.of(connection));

        ProviderConnection updated = service.update(connection.getId().toString(),
                new ProviderConnectionService.ConnectionInput(
                        null, null, null, null, "https://pair.example/v1",
                        null, null, null, null));

        assertEquals("https://pair.example/v1", updated.getBaseUrl());
        assertEquals(ProviderConnection.STATUS_VERIFYING, updated.getStatus());
        assertNull(updated.getLastVerifiedAt());
        assertEquals(revision + 1, updated.getRevision());
    }

    @Test
    void staleVerifyCannotOverwriteConcurrentConfigurationChange() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            byte[] body = "{\"data\":[{\"id\":\"m1\"}]}"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        try {
            TenantContext.setUserId("user-1");
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            ProviderConnection connection = connection("user-1", "deepseek", "Raced");
            connection.setBaseUrl(base);
            connection.setModelDiscovery("remote-models");

            ProviderConnection concurrent = connection("user-1", "deepseek", "Raced");
            concurrent.setId(connection.getId());
            concurrent.setConnectionKey(connection.getConnectionKey());
            concurrent.setBaseUrl("https://pair.example/v1");
            concurrent.setModelDiscovery("remote-models");
            concurrent.setRevision(connection.getRevision() + 1);
            concurrent.setStatus(ProviderConnection.STATUS_VERIFYING);

            java.util.concurrent.atomic.AtomicInteger reads =
                    new java.util.concurrent.atomic.AtomicInteger();
            when(repository.findById(connection.getId())).thenAnswer(invocation ->
                    reads.getAndIncrement() == 0
                            ? Optional.of(connection)
                            : Optional.of(concurrent));

            ProviderConnection result = service.verify(connection.getId().toString());

            assertEquals("https://pair.example/v1", result.getBaseUrl());
            assertEquals(ProviderConnection.STATUS_VERIFYING, result.getStatus());
            assertNull(result.getLastVerifiedAt());
            verify(auditRepository).save(org.mockito.ArgumentMatchers.argThat(entry ->
                    entry != null && "VERIFY_SUPERSEDED".equals(entry.getAction())));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void verifyIgnoresCustomModelDiscoveryUrlOutsideRemoteMode() throws Exception {
        var paths = new java.util.concurrent.CopyOnWriteArrayList<String>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            paths.add(exchange.getRequestURI().getPath());
            byte[] body = "{\"data\":[{\"id\":\"m1\"}]}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        try {
            TenantContext.setUserId("user-1");
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            ProviderConnection connection = connection("user-1", "deepseek", "Model URL");
            connection.setBaseUrl(base);
            connection.setModelDiscovery("curated");
            connection.setModelDiscoveryUrl(
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/custom/models");
            when(repository.findById(connection.getId())).thenReturn(Optional.of(connection));

            ProviderConnection verified = service.verify(connection.getId().toString());

            assertEquals(ProviderConnection.STATUS_READY, verified.getStatus());
            assertEquals(List.of("/v1/models"), paths);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void verifyRequiredCredentialProviderWithNullLinkRecordsDiagnosableFailure() {
        TenantContext.setUserId("user-1");
        when(requesterAuthority.holdsCapabilityAtom(
                com.cc01cc.p.xihe.cp.policy.PermissionAtomCatalog.CAP_INSTANCE_ADMIN))
                .thenReturn(true);
        when(catalog.requiresCredential("deepseek")).thenReturn(true);

        ProviderConnection connection = connection("user-1", "deepseek", "Broken link");
        connection.setOwnerType(ProviderConnection.OWNER_INSTANCE);
        connection.setOwnerId(com.cc01cc.p.xihe.cp.support.TestInstanceIdentity.OWNER_ID);
        connection.setBaseUrl("https://api.deepseek.com/v1");
        connection.setModelDiscovery("remote-models");
        connection.setCredentialId(null);
        when(repository.findById(connection.getId())).thenReturn(Optional.of(connection));

        ProviderConnection verified = service.verify(connection.getId().toString());

        assertEquals(ProviderConnection.STATUS_INVALID_CREDENTIALS, verified.getStatus());
        assertEquals("LLM_CREDENTIALS_INVALID", verified.getLastErrorCode());
        assertNotEquals(ProviderConnection.STATUS_VERIFYING, verified.getStatus());
        verify(credentialAccess, never()).decryptForDelivery(any());
        verify(credentialAccess, never()).decryptForUse(any(), any(), any());
    }

    @Test
    void verifyCredentiallessProviderProceedsWithoutAuthorizationHeader() throws Exception {
        var authHeaders = new java.util.concurrent.CopyOnWriteArrayList<String>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            if (auth != null) {
                authHeaders.add(auth);
            }
            byte[] body = "{\"data\":[{\"id\":\"m1\"}]}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        try {
            TenantContext.setUserId("user-1");
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            ProviderConnection connection = connection("user-1", "ollama", "Local Ollama");
            connection.setBaseUrl(base);
            connection.setModelDiscovery("remote-models");
            connection.setCredentialId(null);
            when(catalog.requiresCredential("ollama")).thenReturn(false);
            when(repository.findById(connection.getId())).thenReturn(Optional.of(connection));

            ProviderConnection verified = service.verify(connection.getId().toString());

            assertEquals(ProviderConnection.STATUS_READY, verified.getStatus());
            assertEquals(List.of(), authHeaders);
            verify(credentialAccess, never()).decryptForDelivery(any());
            verify(credentialAccess, never()).decryptForUse(any(), any(), any());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void verifyReportsAuthenticationFailureWhenProviderReturns401() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.sendResponseHeaders(401, -1);
            exchange.close();
        });
        server.start();
        try {
            TenantContext.setUserId("user-1");
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            ProviderConnection connection = connection("user-1", "deepseek", "Auth failure");
            connection.setBaseUrl(base);
            connection.setModelDiscovery("remote-models");
            connection.setCredentialId(java.util.UUID.randomUUID());
            when(catalog.requiresCredential("deepseek")).thenReturn(true);
            when(credentialAccess.decryptForUse(any(), any(), any())).thenReturn("sk-wrong");
            when(repository.findById(connection.getId())).thenReturn(Optional.of(connection));

            ProviderConnection verified = service.verify(connection.getId().toString());

            assertEquals(ProviderConnection.STATUS_INVALID_CREDENTIALS, verified.getStatus());
            assertEquals("LLM_CREDENTIALS_INVALID", verified.getLastErrorCode());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void verifyAutoFallsBackToManualModelsWhenModelsEndpointIsAbsent() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        server.start();
        try {
            TenantContext.setUserId("user-1");
            ProviderConnection connection = connection("user-1", "ollama", "Auto fallback");
            connection.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
            connection.setModelDiscovery("auto");
            connection.setManualModels("[\"local-model\"]");
            connection.setCredentialId(null);
            when(catalog.requiresCredential("ollama")).thenReturn(false);
            when(repository.findById(connection.getId())).thenReturn(Optional.of(connection));

            ProviderConnection verified = service.verify(connection.getId().toString());

            assertEquals(ProviderConnection.STATUS_READY, verified.getStatus());
        } finally {
            server.stop(0);
        }
    }
}
