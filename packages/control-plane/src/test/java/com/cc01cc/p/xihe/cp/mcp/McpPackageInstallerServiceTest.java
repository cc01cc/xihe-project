package com.cc01cc.p.xihe.cp.mcp;

import static com.cc01cc.p.xihe.cp.mcp.InstanceMcpRegistryTypes.InstanceMcpServerView;
import static com.cc01cc.p.xihe.cp.mcp.InstanceMcpRegistryTypes.UpsertRequest;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** task-1676: directory install -> manifest validation -> bind resolution. */
class McpPackageInstallerServiceTest {

    @TempDir
    Path temp;

    @Test
    void installsDirectoryAndBindsAnAbsoluteProgram() throws Exception {
        McpPackageRepository packages = mock(McpPackageRepository.class);
        InstanceMcpServerRepository servers = mock(InstanceMcpServerRepository.class);
        InstanceMcpRegistryService registry = mock(InstanceMcpRegistryService.class);
        AuditLogger audit = mock(AuditLogger.class);
        ObjectMapper json = new ObjectMapper();
        McpPackageSourceService sources = new McpPackageSourceService(
                registry, json, temp.resolve("packages").toString(),
                temp.resolve("sources").toString());
        McpPackageInstallerService installer = new McpPackageInstallerService(
                packages, servers, registry, sources, audit, json);

        when(packages.findByPackageIdAndVersion(any(), any())).thenReturn(Optional.empty());
        when(packages.findByPackageIdAndDigest(any(), any())).thenReturn(Optional.empty());
        AtomicReference<McpPackage> savedRow = new AtomicReference<>();
        when(packages.save(any(McpPackage.class))).thenAnswer(invocation -> {
            McpPackage row = invocation.getArgument(0);
            savedRow.set(row);
            return row;
        });
        when(packages.findByPackageIdOrderByInstalledAtDesc("io.example.echo"))
                .thenAnswer(invocation -> List.of(savedRow.get()));
        when(servers.findByName("echo")).thenReturn(Optional.empty());
        when(registry.create(eq("admin"), any(UpsertRequest.class)))
                .thenAnswer(invocation -> viewOf(invocation.getArgument(1)));

        Path source = temp.resolve("sources").resolve("echo");
        Files.createDirectories(source);
        Files.writeString(source.resolve("index.js"), "console.log('echo');\n", StandardCharsets.UTF_8);
        Files.writeString(source.resolve(McpPackageManifest.FILE_NAME), """
                {
                  "id": "io.example.echo",
                  "name": "Echo",
                  "version": "1.0.0",
                  "transport": "stdio",
                  "server": {
                    "command": "node",
                    "args": ["-y", "@scope/mcp-server", "index.js"],
                    "cwd": "."
                  },
                  "runtime": { "kind": "node", "minVersion": "20" },
                  "toolAllowlist": ["echo"]
                }
                """, StandardCharsets.UTF_8);

        McpPackageInstallerService.PackageView installed =
                installer.install("admin", new McpPackageInstallerService.InstallRequest(
                        "directory", "echo", null, null));

        assertEquals("io.example.echo", installed.id());
        assertEquals("1.0.0", installed.version());
        assertEquals(64, installed.digest().length());
        assertTrue(installed.sizeBytes() > 0);
        assertTrue(Files.isRegularFile(temp.resolve("packages")
                .resolve("io.example.echo").resolve("1.0.0").resolve("index.js")));
        ArgumentCaptor<McpPackage> saved = ArgumentCaptor.forClass(McpPackage.class);
        verify(packages).save(saved.capture());
        assertEquals("io.example.echo/1.0.0", saved.getValue().getInstallPath());

        InstanceMcpServerView view = installer.bind("admin", "io.example.echo", null);
        assertEquals("io.example.echo", view.name());
        ArgumentCaptor<UpsertRequest> bound = ArgumentCaptor.forClass(UpsertRequest.class);
        verify(registry).create(eq("admin"), bound.capture());
        assertEquals("node", bound.getValue().command());
        assertEquals(3, bound.getValue().args().size());
        assertEquals("-y", bound.getValue().args().get(0));
        assertEquals("@scope/mcp-server", bound.getValue().args().get(1));
        assertTrue(Path.of(bound.getValue().args().get(2)).isAbsolute());
        assertFalse(bound.getValue().args().get(2).equals("index.js"));
    }

    @Test
    void rejectsEnvInAManifest() {
        CpApiException error = assertThrows(CpApiException.class, () ->
                McpPackageManifest.parse("""
                        {
                          "id": "io.example.echo",
                          "version": "1.0.0",
                          "transport": "stdio",
                          "server": { "command": "node", "env": { "TOKEN": "x" } }
                        }
                        """.getBytes(StandardCharsets.UTF_8)));

        assertEquals(McpPackageManifest.ERROR_CODE, error.getCode());
    }

    private static InstanceMcpServerView viewOf(UpsertRequest request) {
        return new InstanceMcpServerView(
                "00000000-0000-0000-0000-000000000001",
                request.name(),
                request.transport(),
                request.url(),
                request.command(),
                request.args(),
                request.cwd(),
                true,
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
