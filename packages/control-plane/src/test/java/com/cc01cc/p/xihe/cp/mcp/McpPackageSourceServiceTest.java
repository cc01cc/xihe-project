package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.sun.net.httpserver.HttpServer;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * task-1992: URL MCP packages use the same restart-safe downloader as the Node runtime. The
 * endpoint allow-list stays mandatory for the initial URL and every redirect hop.
 */
class McpPackageSourceServiceTest {

    @TempDir
    Path temp;

    private HttpServer server;
    private final AtomicInteger rangeRequests = new AtomicInteger();
    private final AtomicReference<String> lastRange = new AtomicReference<>();

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void aUrlPackageResumesFromTheRetainedPartial() throws Exception {
        byte[] zip = zipWithManifest();
        startServer(zip);
        String digest = digest(zip);
        InstanceMcpRegistryService registry = mock(InstanceMcpRegistryService.class);
        when(registry.isAllowedEndpoint(org.mockito.ArgumentMatchers.anyString())).thenReturn(true);
        McpPackageSourceService sources = new McpPackageSourceService(registry, new ObjectMapper(),
                temp.resolve("packages").toString(), temp.resolve("sources").toString());
        Path cache = temp.resolve("packages").resolve(".downloads");
        Files.createDirectories(cache);
        String key = "package-" + digest.substring(0, 12);
        Files.write(cache.resolve(key + ".part"), java.util.Arrays.copyOf(zip, 10));
        Files.writeString(cache.resolve(key + ".part.json"), sidecar(uri("/package.zip"), 10));

        McpPackageSourceService.PreparedSource prepared =
                sources.prepare("url", uri("/package.zip").toString(), digest);

        assertEquals(digest, prepared.digest());
        assertTrue(Files.isRegularFile(prepared.staging().resolve("manifest.json")));
        assertEquals(1, rangeRequests.get());
        assertEquals("bytes=10-", lastRange.get());
    }

    @Test
    void aUrlOutsideTheEndpointAllowListIsRejectedBeforeDownload() throws Exception {
        startServer(zipWithManifest());
        InstanceMcpRegistryService registry = mock(InstanceMcpRegistryService.class);
        when(registry.isAllowedEndpoint(org.mockito.ArgumentMatchers.anyString())).thenReturn(false);
        McpPackageSourceService sources = new McpPackageSourceService(registry, new ObjectMapper(),
                temp.resolve("packages").toString(), temp.resolve("sources").toString());

        assertThrows(CpApiException.class, () ->
                sources.prepare("url", uri("/package.zip").toString(), "0".repeat(64)));
    }

    private void startServer(byte[] zip) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                String range = exchange.getRequestHeaders().getFirst("Range");
                if (range != null) {
                    rangeRequests.incrementAndGet();
                    lastRange.set(range);
                }
                long offset = 0L;
                if (range != null) {
                    offset = Long.parseLong(range.substring("bytes=".length(),
                            range.indexOf('-')));
                    if (offset >= zip.length) {
                        exchange.getResponseHeaders().add("Content-Range",
                                "bytes */" + zip.length);
                        exchange.sendResponseHeaders(416, -1);
                        return;
                    }
                    exchange.getResponseHeaders().add("Content-Range",
                            "bytes " + offset + "-" + (zip.length - 1) + "/" + zip.length);
                    exchange.sendResponseHeaders(206, zip.length - (int) offset);
                    exchange.getResponseBody().write(zip, (int) offset,
                            zip.length - (int) offset);
                    return;
                }
                exchange.getResponseHeaders().add("ETag", "\"v1\"");
                exchange.sendResponseHeaders(200, zip.length);
                exchange.getResponseBody().write(zip);
            } catch (IOException ignored) {
                exchange.close();
            }
        });
        server.start();
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path);
    }

    private static String sidecar(URI uri, int downloaded) {
        return """
                {"source":"%s","etag":"\\"v1\\"","totalBytes":%d,"downloadedBytes":%d}
                """.formatted(uri, zipWithManifest().length, downloaded);
    }

    private static byte[] zipWithManifest() {
        try {
            var bytes = new java.io.ByteArrayOutputStream();
            try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
                zip.putNextEntry(new ZipEntry("manifest.json"));
                zip.write("""
                        {"id":"io.example.echo","name":"Echo","version":"1.0.0","transport":"stdio",
                         "server":{"command":"node","args":["index.js"],"cwd":"."},
                         "runtime":{"kind":"node","minVersion":"20"},"toolAllowlist":["echo"]}
                        """.getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
                zip.putNextEntry(new ZipEntry("index.js"));
                zip.write("console.log('echo');\n".getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
            return bytes.toByteArray();
        } catch (IOException error) {
            throw new IllegalStateException(error);
        }
    }

    private static String digest(byte[] body) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(sha.digest(body));
        } catch (Exception error) {
            throw new IllegalStateException(error);
        }
    }
}
