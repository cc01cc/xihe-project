package com.cc01cc.p.xihe.cp.runtime;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * task-1992: the Node archive consumer keeps one stable {@code .downloads/<key>.partial} entry, so
 * an interrupted install can resume instead of losing the partial with a random staging directory.
 */
class NodeArchiveInstallerTest {

    private static final byte[] BODY =
            "node-archive-fixture-0123456789abcdef".getBytes(StandardCharsets.UTF_8);

    @TempDir
    Path temp;

    @Test
    void aLocalArchivePublishesUnderTheStableKey() throws Exception {
        Path local = temp.resolve("node.zip");
        Files.write(local, BODY);
        Path cache = temp.resolve("downloads");
        NodeArchiveInstaller installer = installer(digest(BODY), local.toUri());

        Path archive = installer.downloadResumable(cache, client(), (state, done, total) -> { });

        assertEquals(key(digest(BODY)) + ".zip", archive.getFileName().toString());
        assertArrayEquals(BODY, Files.readAllBytes(archive));
        assertFalse(Files.exists(cache.resolve(key(digest(BODY)) + ".partial")));
    }

    @Test
    void aDigestMismatchNeverPublishes() throws Exception {
        Path local = temp.resolve("node.zip");
        Files.write(local, BODY);
        Path cache = temp.resolve("downloads");
        NodeArchiveInstaller installer = installer("0".repeat(64), local.toUri());

        assertThrows(CpApiException.class,
                () -> installer.downloadResumable(cache, client(), (state, done, total) -> { }));

        assertFalse(Files.exists(cache.resolve(key("0".repeat(64)) + ".zip")));
        assertFalse(Files.exists(cache.resolve(key("0".repeat(64)) + ".partial")));
    }

    @Test
    void aPlainHttpMirrorIsRejectedBeforeAnyDownload() {
        NodeArchiveInstaller installer = installer(digest(BODY),
                URI.create("http://mirror.invalid/node.zip"));
        CpApiException failure = assertThrows(CpApiException.class, () ->
                installer.downloadResumable(temp.resolve("downloads"), client(),
                        (state, done, total) -> { }));
        assertEquals(NodeRuntimeManager.NODE_RUNTIME_DOWNLOAD_FAILED, failure.getCode());
    }

    @Test
    void aFailedInstallKeepsTheResumablePartialOutsideStaging() throws Exception {
        Path root = temp.resolve("node-root");
        Path cache = root.resolve(".downloads");
        Files.createDirectories(cache);
        String key = key(digest(BODY));
        Files.write(cache.resolve(key + ".partial"),
                java.util.Arrays.copyOf(BODY, 12));
        Files.writeString(cache.resolve(key + ".partial.json"), sidecar(key, 12));

        NodeRuntimeManager manager = new NodeRuntimeManager(root,
                release(digest(BODY), URI.create("https://127.0.0.1:1/archive")),
                mock(AuditLogger.class), new ObjectMapper());

        assertThrows(CpApiException.class, () -> manager.install("admin"));

        assertTrue(Files.isRegularFile(cache.resolve(key + ".partial")),
                "a failed install must keep the resumable partial");
        assertEquals(12L, Files.size(cache.resolve(key + ".partial")));
        Path stagingRoot = root.resolve(".staging");
        if (Files.isDirectory(stagingRoot)) {
            try (var entries = Files.list(stagingRoot)) {
                assertTrue(entries.findAny().isEmpty(),
                        "the random staging directory is still removed on failure");
            }
        }
    }

    private NodeRelease release(String sha256, URI source) {
        return new NodeRelease("1.2.3", "win-x64", "node-v1.2.3-win-x64.zip",
                source, source.getScheme().equals("file") ? "local" : "mirror",
                source.toString(), sha256, BODY.length);
    }

    private NodeArchiveInstaller installer(String sha256, URI source) {
        return new NodeArchiveInstaller(release(sha256, source), new ObjectMapper());
    }

    private static HttpClient client() {
        return HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    private static String key(String sha256) {
        return "1.2.3-win-x64-" + sha256.substring(0, 12);
    }

    private static String sidecar(String key, int downloaded) {
        return """
                {"source":"https://127.0.0.1:1/archive","etag":"\\"v1\\"","totalBytes":%d,"downloadedBytes":%d}
                """.formatted(BODY.length, downloaded);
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
