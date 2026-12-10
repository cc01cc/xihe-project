package com.cc01cc.p.xihe.cp.mcp;

import static com.cc01cc.p.xihe.cp.mcp.InstanceMcpRegistryTypes.InstanceMcpServerView;
import static com.cc01cc.p.xihe.cp.mcp.InstanceMcpRegistryTypes.UpsertRequest;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.runtime.ManagedRuntimeService.ResolvedCommand;
import com.cc01cc.p.xihe.cp.runtime.NodeRuntimeManager;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** task-1677: catalog metadata rules and the one-click add face. */
class McpCatalogServiceTest {

    @TempDir
    Path temp;

    @Test
    void loadsReadyEntriesAndAddsThemDisabledWhenNeeded() throws Exception {
        McpCatalogService service = serviceWith("""
                {
                  "version": 1,
                  "entries": [
                    {
                      "id": "context7",
                      "name": "Context7",
                      "category": "docs",
                      "description": "docs",
                      "transport": "http",
                      "url": "https://mcp.context7.com/mcp",
                      "risk": "low",
                      "sideEffect": "read",
                      "defaultEnabled": true,
                      "availability": "ready"
                    },
                    {
                      "id": "linear",
                      "name": "Linear",
                      "category": "tasks",
                      "description": "tasks",
                      "transport": "http",
                      "url": "https://mcp.linear.app/mcp/readonly",
                      "credential": { "required": true, "kind": "oauth" },
                      "risk": "medium",
                      "sideEffect": "read",
                      "defaultEnabled": false,
                      "availability": "oauth_required"
                    }
                  ]
                }
                """);

        assertEquals(2, service.catalog().count());
        when(registry.create(eq("admin"), any(UpsertRequest.class)))
                .thenAnswer(invocation -> viewOf(invocation.getArgument(1)));

        McpCatalogService.AddResult added =
                service.add("admin", "context7", new McpCatalogService.AddRequest(null, null));
        ArgumentCaptor<UpsertRequest> captured = ArgumentCaptor.forClass(UpsertRequest.class);
        verify(registry).create(eq("admin"), captured.capture());
        assertTrue(captured.getValue().enabled());
        assertEquals("context7", captured.getValue().catalogId());
        assertFalse(added.credentialRequired());

        McpCatalogService.AddResult oauth =
                service.add("admin", "linear", null);
        ArgumentCaptor<UpsertRequest> oauthCaptured = ArgumentCaptor.forClass(UpsertRequest.class);
        verify(registry, times(2)).create(eq("admin"), oauthCaptured.capture());
        UpsertRequest oauthWrite = oauthCaptured.getAllValues().get(1);
        assertFalse(oauthWrite.enabled());
        assertEquals("linear", oauthWrite.catalogId());
        assertTrue(oauth.credentialRequired());

        CpApiException enableOauth = assertThrows(CpApiException.class,
                () -> service.add("admin", "linear", new McpCatalogService.AddRequest(null, true)));
        assertEquals("MCP_CREDENTIAL_REQUIRED", enableOauth.getCode());
    }

    @Test
    void rejectsForbiddenDefaultEntries() throws Exception {
        McpCatalogService service = serviceWith("""
                {
                  "version": 1,
                  "entries": [
                    {
                      "id": "filesystem",
                      "name": "Filesystem",
                      "category": "files",
                      "description": "files",
                      "transport": "stdio",
                      "command": "npx",
                      "risk": "low",
                      "sideEffect": "read",
                      "defaultEnabled": false,
                      "availability": "runtime_required"
                    }
                  ]
                }
                """);

        CpApiException error = assertThrows(CpApiException.class, service::catalog);
        assertEquals("MCP_CATALOG_INVALID", error.getCode());
    }

    @Test
    void shipsAValidCatalog() {
        McpCatalogService service = new McpCatalogService(
                mock(InstanceMcpRegistryService.class),
                mock(AuditLogger.class),
                new ObjectMapper(),
                "");

        assertEquals(9, service.catalog().count());
        assertTrue(service.catalog().entries().stream()
                .filter(entry -> "playwright".equals(entry.id()))
                .findFirst().orElseThrow().defaultEnabled());
    }

    @Test
    void httpCatalogEntriesCreateWithoutStdioFields() {
        registry = mock(InstanceMcpRegistryService.class);
        when(registry.create(eq("admin"), any(UpsertRequest.class)))
                .thenAnswer(invocation -> viewOf(invocation.getArgument(1)));
        McpCatalogService service = new McpCatalogService(
                registry, mock(AuditLogger.class), new ObjectMapper(), "");
        List<McpCatalogService.CatalogEntry> remoteEntries = service.catalog().entries().stream()
                .filter(entry -> "http".equals(entry.transport()) || "sse".equals(entry.transport()))
                .toList();
        assertFalse(remoteEntries.isEmpty());

        for (McpCatalogService.CatalogEntry entry : remoteEntries) {
            service.add("admin", entry.id(), new McpCatalogService.AddRequest(null, false));
        }

        ArgumentCaptor<UpsertRequest> captured = ArgumentCaptor.forClass(UpsertRequest.class);
        verify(registry, times(remoteEntries.size())).create(eq("admin"), captured.capture());
        for (UpsertRequest request : captured.getAllValues()) {
            assertNull(request.command());
            assertNull(request.args());
            assertNull(request.cwd());
            assertNull(request.packageId());
            assertNull(request.packageVersion());
            assertNull(request.packageDigest());
            assertTrue(request.stdioOnlyFields().isEmpty());
        }
    }

    @Test
    void remoteUpsertNamesEveryForbiddenStdioField() {
        UpsertRequest request = new UpsertRequest(
                "remote-with-stdio-fields", "http", "https://example.invalid/mcp",
                "npx", List.of("server.js"), ".", true, null, null, null,
                "pkg", "1.0", "0".repeat(64), null);

        assertEquals(List.of("command", "args", "cwd", "packageId", "packageVersion",
                "packageDigest"), request.stdioOnlyFields());
    }

    @Test
    void stdioEntriesKeepCommandAndArguments() throws Exception {
        McpCatalogService service = serviceWith("""
                {
                  "version": 1,
                  "entries": [
                    {
                      "id": "local-tool",
                      "name": "Local tool",
                      "category": "tools",
                      "description": "stdio",
                      "transport": "stdio",
                      "command": "node",
                      "args": ["server.js"],
                      "risk": "low",
                      "sideEffect": "read",
                      "defaultEnabled": false,
                      "availability": "ready"
                    }
                  ]
                }
                """);
        when(registry.create(eq("admin"), any(UpsertRequest.class)))
                .thenAnswer(invocation -> viewOf(invocation.getArgument(1)));

        service.add("admin", "local-tool", null);

        ArgumentCaptor<UpsertRequest> captured = ArgumentCaptor.forClass(UpsertRequest.class);
        verify(registry).create(eq("admin"), captured.capture());
        assertEquals("node", captured.getValue().command());
        assertEquals(List.of("server.js"), captured.getValue().args());
    }

    @Test
    void failedStartupStopsProcessAndDeletesNewRegistration() throws Exception {
        Path catalog = temp.resolve("startup-catalog.json");
        Files.writeString(catalog, """
                {"version":1,"entries":[{"id":"playwright","name":"Playwright",
                "transport":"stdio","command":"npx","args":[],
                "runtime":{"kind":"node"},"risk":"medium","sideEffect":"browser",
                "defaultEnabled":true,"availability":"runtime_required"}]}
                """, StandardCharsets.UTF_8);
        InstanceMcpRegistryService mockRegistry = mock(InstanceMcpRegistryService.class);
        NodeRuntimeManager runtimes = mock(NodeRuntimeManager.class);
        McpCatalogStartupVerifier verifier = mock(McpCatalogStartupVerifier.class);
        when(runtimes.resolve(eq("npx"), any())).thenReturn(new ResolvedCommand("node", List.of()));
        when(verifier.workspaceFor("admin")).thenReturn("workspace");
        when(mockRegistry.create(eq("admin"), any())).thenAnswer(invocation -> viewOf(invocation.getArgument(1)));
        doThrow(new IllegalStateException("startup failed")).when(verifier)
                .verify("workspace", "playwright", "playwright");
        when(verifier.stop("workspace", "playwright")).thenReturn(true);
        McpCatalogService service = new McpCatalogService(mockRegistry, mock(AuditLogger.class),
                new ObjectMapper(), runtimes, verifier, catalog.toString());

        CpApiException error = assertThrows(CpApiException.class,
                () -> service.add("admin", "playwright", null));
        assertEquals("MCP_STARTUP_FAILED", error.getCode());
        assertTrue(error.getMessage().contains("registration cleanup=true"));
        verify(verifier).stop("workspace", "playwright");
        verify(mockRegistry).delete("admin", "playwright");
    }

    @Test
    void failedStartupDeletesRegistrationEvenWhenProcessStopFails() throws Exception {
        Path catalog = temp.resolve("startup-catalog-stop-fails.json");
        Files.writeString(catalog, """
                {"version":1,"entries":[{"id":"playwright","name":"Playwright",
                "transport":"stdio","command":"npx","args":[],
                "runtime":{"kind":"node"},"risk":"medium","sideEffect":"browser",
                "defaultEnabled":true,"availability":"runtime_required"}]}
                """, StandardCharsets.UTF_8);
        InstanceMcpRegistryService mockRegistry = mock(InstanceMcpRegistryService.class);
        NodeRuntimeManager runtimes = mock(NodeRuntimeManager.class);
        McpCatalogStartupVerifier verifier = mock(McpCatalogStartupVerifier.class);
        when(runtimes.resolve(eq("npx"), any())).thenReturn(new ResolvedCommand("node", List.of()));
        when(verifier.workspaceFor("admin")).thenReturn("workspace");
        when(mockRegistry.create(eq("admin"), any())).thenAnswer(invocation -> viewOf(invocation.getArgument(1)));
        doThrow(new IllegalStateException("startup failed")).when(verifier)
                .verify("workspace", "playwright", "playwright");
        doThrow(new IllegalStateException("stop failed")).when(verifier)
                .stop("workspace", "playwright");
        McpCatalogService service = new McpCatalogService(mockRegistry, mock(AuditLogger.class),
                new ObjectMapper(), runtimes, verifier, catalog.toString());

        CpApiException error = assertThrows(CpApiException.class,
                () -> service.add("admin", "playwright", null));
        assertEquals("MCP_STARTUP_FAILED", error.getCode());
        assertTrue(error.getMessage().contains("registration cleanup=true"));
        verify(mockRegistry).delete("admin", "playwright");
        verify(verifier).refreshProjection("workspace");
    }

    private McpCatalogService serviceWith(String body) throws Exception {
        Path catalog = temp.resolve("mcp-catalog.json");
        Files.writeString(catalog, body, StandardCharsets.UTF_8);
        registry = mock(InstanceMcpRegistryService.class);
        return new McpCatalogService(registry, mock(AuditLogger.class),
                new ObjectMapper(), catalog.toString());
    }

    private InstanceMcpRegistryService registry;

    private static InstanceMcpServerView viewOf(UpsertRequest request) {
        return new InstanceMcpServerView(
                "00000000-0000-0000-0000-000000000002",
                request.name(),
                request.transport(),
                request.url(),
                request.command(),
                request.args(),
                request.cwd(),
                request.enabled() == null || request.enabled(),
                request.toolAllowlist(),
                null,
                "instance",
                request.packageId(),
                request.packageVersion(),
                request.packageDigest(),
                request.catalogId(),
                Instant.now(),
                Instant.now());
    }
}
