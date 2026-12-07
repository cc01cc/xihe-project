package com.cc01cc.p.xihe.cp.runtime;

import com.sun.net.httpserver.HttpServer;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ResumableDownloaderTest {

    private static final byte[] BODY =
            "resumable-download-fixture-0123456789abcdef".getBytes(StandardCharsets.UTF_8);
    private static final String SHA256 =
            "8eac88a218ca4a779d203b9ad194c2ba206373a41e601df0918a561a11f850d2";
    private static final String WRONG_SHA256 = "0".repeat(64);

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
    void resumesFromPartialAfterAFirstAttemptStopsShort() throws Exception {
        startServer();
        URI uri = uri("/short");
        Path cache = temp.resolve("cache");
        Files.createDirectories(cache);
        ResumableDownloadRequest request = request(uri, cache, SHA256);
        ResumableDownloader downloader = downloader(2);

        assertThrows(ResumableDownloadException.class,
                () -> downloader(1).download(request, (written, total) -> { }));
        assertTrue(Files.isRegularFile(cache.resolve("payload.bin.part")));

        downloader.download(request, (written, total) -> { });
        assertArrayEquals(BODY, Files.readAllBytes(cache.resolve("payload.bin")));
        assertFalse(Files.exists(cache.resolve("payload.bin.part")));
        assertEquals(1, rangeRequests.get());
        assertEquals("bytes=20-", lastRange.get());
    }

    @Test
    void restartResumesFromTheSidecarOffset() throws Exception {
        startServer();
        URI uri = uri("/plain");
        Path cache = temp.resolve("cache");
        Files.createDirectories(cache);
        Files.write(cache.resolve("payload.bin.part"), Arrays.copyOf(BODY, 20));
        Files.writeString(cache.resolve("payload.bin.part.json"), sidecar(uri, 20));

        downloader(1).download(request(uri, cache, SHA256), (written, total) -> { });

        assertArrayEquals(BODY, Files.readAllBytes(cache.resolve("payload.bin")));
        assertEquals(1, rangeRequests.get());
        assertEquals("bytes=20-", lastRange.get());
    }

    @Test
    void aPlainTwoHundredRewritesThePartial() throws Exception {
        startServer();
        URI uri = uri("/plain");
        Path cache = temp.resolve("cache");
        Files.createDirectories(cache);
        Files.writeString(cache.resolve("payload.bin.part"), "stale-prefix");
        Files.writeString(cache.resolve("payload.bin.part.json"), sidecar(uri, 12));

        downloader(1).download(request(uri, cache, SHA256), (written, total) -> { });

        assertArrayEquals(BODY, Files.readAllBytes(cache.resolve("payload.bin")));
        assertEquals(1, rangeRequests.get());
    }

    @Test
    void rejectsAContentRangeThatStartsAtTheWrongOffset() throws Exception {
        startServer();
        URI uri = uri("/mismatch");
        Path cache = temp.resolve("cache");
        Files.createDirectories(cache);
        Files.write(cache.resolve("payload.bin.part"), Arrays.copyOf(BODY, 4));
        Files.writeString(cache.resolve("payload.bin.part.json"), sidecar(uri, 4));

        assertThrows(ResumableDownloadException.class,
                () -> downloader(1).download(request(uri, cache, SHA256),
                        (written, total) -> { }));
    }

    @Test
    void changedEtagDiscardsThePartial() throws Exception {
        startServer();
        URI uri = uri("/etag");
        Path cache = temp.resolve("cache");
        Files.createDirectories(cache);
        Files.write(cache.resolve("payload.bin.part"), Arrays.copyOf(BODY, 4));
        Files.writeString(cache.resolve("payload.bin.part.json"), """
                {"source":"%s","etag":"\\"v1\\"","totalBytes":43,"downloadedBytes":4}
                """.formatted(uri));

        assertThrows(ResumableDownloadException.class,
                () -> downloader(1).download(request(uri, cache, SHA256),
                        (written, total) -> { }));
    }

    @Test
    void stopsAtTheRedirectLimit() throws Exception {
        startServer();
        ResumableDownloadException failure = assertThrows(ResumableDownloadException.class,
                () -> downloader(1).download(request(uri("/redirect"), temp.resolve("cache"),
                        SHA256), (written, total) -> { }));
        assertEquals(ResumableDownloader.REDIRECT_LIMIT, failure.code());
    }

    @Test
    void rejectsAPathOutsideTheCache() {
        ResumableDownloadException failure = assertThrows(ResumableDownloadException.class,
                () -> downloader(1).state(new ResumableDownloadRequest(
                        URI.create("http://127.0.0.1:1/payload"), temp.resolve("cache"),
                        "../payload.part", "payload.bin", BODY.length, 0L, null,
                        Duration.ofSeconds(1), null)));
        assertEquals(ResumableDownloader.PATH_ESCAPE, failure.code());
    }

    @Test
    void digestFailureRemovesThePartialWithoutPublishing() throws Exception {
        startServer();
        Path cache = temp.resolve("cache");
        ResumableDownloadException failure = assertThrows(ResumableDownloadException.class,
                () -> downloader(1).download(request(uri("/payload"), cache, WRONG_SHA256),
                        (written, total) -> { }));
        assertEquals(ResumableDownloader.DIGEST_MISMATCH, failure.code());
        assertFalse(Files.exists(cache.resolve("payload.bin.part")));
        assertFalse(Files.exists(cache.resolve("payload.bin")));
    }

    @Test
    void satisfiedFourSixteenPublishesThePartial() throws Exception {
        startServer();
        URI uri = uri("/payload");
        Path cache = temp.resolve("cache");
        Files.createDirectories(cache);
        Files.write(cache.resolve("payload.bin.part"), BODY);
        Files.writeString(cache.resolve("payload.bin.part.json"), sidecar(uri, BODY.length));

        downloader(1).download(request(uri, cache, SHA256), (written, total) -> { });

        assertArrayEquals(BODY, Files.readAllBytes(cache.resolve("payload.bin")));
    }

    @Test
    void anUnsatisfiedFourSixteenAtTheWrongOffsetRestartsFromZero() throws Exception {
        startServer();
        URI uri = uri("/plain");
        Path cache = temp.resolve("cache");
        Files.createDirectories(cache);
        Files.writeString(cache.resolve("payload.bin.part"), "stale-prefix");
        Files.writeString(cache.resolve("payload.bin.part.json"), sidecar(uri, 12));

        downloader(1).download(request(uri, cache, SHA256), (written, total) -> { });

        assertArrayEquals(BODY, Files.readAllBytes(cache.resolve("payload.bin")));
        assertEquals(1, rangeRequests.get());
    }

    @Test
    void aTransientShortReadIsRetriedAndKeepsThePartial() throws Exception {
        startServer();
        URI uri = uri("/flaky");
        Path cache = temp.resolve("cache");

        ResumableDownloadException failure = assertThrows(ResumableDownloadException.class,
                () -> downloader(1).download(request(uri, cache, SHA256),
                        (written, total) -> { }));

        assertEquals(ResumableDownloader.SIZE_MISMATCH, failure.code());
        assertTrue(failure.retryable());
        assertTrue(Files.isRegularFile(cache.resolve("payload.bin.part")));
    }

    @Test
    void aStateReadReportsTheResumablePartialAndItsLastAttempt() throws Exception {
        startServer();
        URI uri = uri("/plain");
        Path cache = temp.resolve("cache");
        Files.createDirectories(cache);
        Files.write(cache.resolve("payload.bin.part"), Arrays.copyOf(BODY, 20));
        Files.writeString(cache.resolve("payload.bin.part.json"),
                sidecarWithAttempt(uri, 20, "2026-12-07T00:00:00Z"));

        ResumableDownloader.DownloadState state =
                downloader(1).state(request(uri, cache, SHA256));

        assertTrue(state.resumable());
        assertEquals(20L, state.partialBytes());
        assertEquals(BODY.length, state.totalBytes());
        assertEquals("2026-12-07T00:00:00Z", state.lastAttemptAt().toString());
    }

    private void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                if ("/redirect".equals(path)) {
                    exchange.getResponseHeaders().add("Location", "/redirect");
                    exchange.sendResponseHeaders(302, -1);
                    return;
                }
                String range = exchange.getRequestHeaders().getFirst("Range");
                if (range != null) {
                    rangeRequests.incrementAndGet();
                    lastRange.set(range);
                }
                if ("/short".equals(path)) {
                    exchange.getResponseHeaders().add("ETag", "\"v1\"");
                    if (range != null) {
                        long offset = Long.parseLong(range.substring("bytes=".length(),
                                range.indexOf('-')));
                        exchange.getResponseHeaders().add("Content-Range",
                                "bytes " + offset + "-" + (BODY.length - 1)
                                        + "/" + BODY.length);
                        exchange.sendResponseHeaders(206, BODY.length - (int) offset);
                        exchange.getResponseBody().write(BODY, (int) offset,
                                BODY.length - (int) offset);
                        return;
                    }
                    exchange.sendResponseHeaders(200, 20);
                    exchange.getResponseBody().write(BODY, 0, 20);
                    return;
                }
                if ("/plain".equals(path)) {
                    exchange.getResponseHeaders().add("ETag", "\"v1\"");
                    exchange.sendResponseHeaders(200, BODY.length);
                    exchange.getResponseBody().write(BODY);
                    return;
                }
                if ("/mismatch".equals(path)) {
                    exchange.getResponseHeaders().add("ETag", "\"v1\"");
                    exchange.getResponseHeaders().add("Content-Range", "bytes 0-3/" + BODY.length);
                    exchange.sendResponseHeaders(206, 4);
                    exchange.getResponseBody().write(BODY, 0, 4);
                    return;
                }
                if ("/flaky".equals(path)) {
                    exchange.getResponseHeaders().add("ETag", "\"v1\"");
                    exchange.sendResponseHeaders(200, BODY.length);
                    exchange.getResponseBody().write(BODY, 0, 20);
                    exchange.getResponseBody().flush();
                    exchange.close();
                    return;
                }
                if ("/etag".equals(path)) {
                    exchange.getResponseHeaders().add("ETag", "\"v2\"");
                    exchange.getResponseHeaders().add("Content-Range",
                            "bytes 4-" + (BODY.length - 1) + "/" + BODY.length);
                    exchange.sendResponseHeaders(206, BODY.length - 4);
                    exchange.getResponseBody().write(BODY, 4, BODY.length - 4);
                    return;
                }
                long offset = 0L;
                if (range != null) {
                    offset = Long.parseLong(range.substring("bytes=".length(),
                            range.indexOf('-')));
                    if (offset >= BODY.length) {
                        exchange.getResponseHeaders().add("Content-Range",
                                "bytes */" + BODY.length);
                        exchange.sendResponseHeaders(416, -1);
                        return;
                    }
                }
                exchange.getResponseHeaders().add("ETag", "\"v1\"");
                if (offset > 0) {
                    exchange.getResponseHeaders().add("Content-Range",
                            "bytes " + offset + "-" + (BODY.length - 1) + "/" + BODY.length);
                    exchange.sendResponseHeaders(206, BODY.length - (int) offset);
                    exchange.getResponseBody().write(BODY, (int) offset,
                            BODY.length - (int) offset);
                    return;
                }
                exchange.sendResponseHeaders(200, BODY.length);
                exchange.getResponseBody().write(BODY);
            } catch (IOException failure) {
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
                {"source":"%s","etag":"\\"v1\\"","totalBytes":43,"downloadedBytes":%d}
                """.formatted(uri, downloaded);
    }

    private static String sidecarWithAttempt(URI uri, int downloaded, String at) {
        return """
                {"source":"%s","etag":"\\"v1\\"","totalBytes":43,"downloadedBytes":%d,"lastAttemptAt":"%s"}
                """.formatted(uri, downloaded, at);
    }

    private static ResumableDownloadRequest request(URI uri, Path cache, String sha256) {
        return new ResumableDownloadRequest(uri, cache, "payload.bin.part", "payload.bin",
                BODY.length, 0L, sha256, Duration.ofSeconds(2), null);
    }

    private ResumableDownloader downloader(int attempts) {
        HttpClient http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        return new ResumableDownloader(new ObjectMapper(), http, attempts,
                Duration.ofMillis(1), Duration.ofMillis(1), 0, duration -> { });
    }
}
