package com.cc01cc.p.xihe.cp.egress;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1736: proves the transport connects to the validated address, not to a
 * second DNS answer, while keeping the original host for SNI and certificate
 * verification.
 */
class OutboundHttpExecutorTest {

    private static final String PASSWORD = "changeit";
    private static final AtomicInteger FINAL_HITS = new AtomicInteger();

    private static Path keyStorePath;
    private static HttpsServer server;
    private static SSLContext clientContext;
    private static int port;

    @BeforeAll
    static void startTlsServer() throws Exception {
        keyStorePath = Files.createTempDirectory("pinned-egress-").resolve("test.p12");
        generateCertificate(keyStorePath);
        KeyStore keyStore = loadKeyStore();

        KeyManagerFactory keys = KeyManagerFactory.getInstance(
                KeyManagerFactory.getDefaultAlgorithm());
        keys.init(keyStore, PASSWORD.toCharArray());
        TrustManagerFactory trust = TrustManagerFactory.getInstance(
                TrustManagerFactory.getDefaultAlgorithm());
        trust.init(keyStore);

        SSLContext serverContext = SSLContext.getInstance("TLS");
        serverContext.init(keys.getKeyManagers(), null, null);
        clientContext = SSLContext.getInstance("TLS");
        clientContext.init(null, trust.getTrustManagers(), null);

        server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(serverContext));
        server.createContext("/models", exchange -> respond(exchange, 200, "{\"data\":[]}"));
        server.createContext("/redirect", exchange -> {
            exchange.getResponseHeaders().add("Location", "/final");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/final", exchange -> {
            FINAL_HITS.incrementAndGet();
            respond(exchange, 200, "followed");
        });
        server.createContext("/slow", exchange -> {
            try {
                Thread.sleep(1500);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            respond(exchange, 200, "late");
        });
        server.start();
        port = server.getAddress().getPort();
    }

    @AfterAll
    static void stopTlsServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void pinnedAddressIsUsedWithoutResolvingTheUrlHost() throws Exception {
        OutboundHttpExecutor executor = new OutboundHttpExecutor(clientContext.getSocketFactory());
        OutboundTarget target = target("pinned.invalid");

        try (OutboundHttpResponse response = executor.execute(target, "GET",
                Map.of("Accept", "application/json"), null,
                Duration.ofSeconds(3), Duration.ofSeconds(3))) {
            assertEquals(200, response.statusCode());
            assertEquals("{\"data\":[]}", read(response));
        }
        assertTrue(executor.pinnedSocketCreations() > 0,
                "the pinned socket factory must create the TCP socket");
    }

    @Test
    void certificateIsStillCheckedAgainstTheOriginalHost() throws Exception {
        OutboundHttpExecutor executor = new OutboundHttpExecutor(clientContext.getSocketFactory());
        OutboundTarget target = target("other.invalid");

        assertThrows(IOException.class, () -> executor.execute(target, "GET", Map.of(), null,
                Duration.ofSeconds(3), Duration.ofSeconds(3)));
    }

    @Test
    void explicitLoopbackExceptionUsesTheValidatedAddresses() throws Exception {
        OutboundUrlPolicy policy = new OutboundUrlPolicy("127.0.0.1,localhost", true);
        OutboundTarget target = policy.resolveForConnection(
                "https://localhost:" + port + "/models", "Base URL");
        OutboundHttpExecutor executor = new OutboundHttpExecutor(clientContext.getSocketFactory());

        try (OutboundHttpResponse response = executor.execute(target, "GET", Map.of(), null,
                Duration.ofSeconds(3), Duration.ofSeconds(3))) {
            assertEquals(200, response.statusCode());
        }
    }

    @Test
    void privateAddressIsRejectedBeforeAnyConnection() {
        OutboundUrlPolicy policy = new OutboundUrlPolicy("127.0.0.1", true);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> policy.resolveForConnection("https://10.0.0.1/v1", "Base URL"));

        assertTrue(error.getMessage().contains("private"));
    }

    @Test
    void redirectsAreNotFollowed() throws Exception {
        FINAL_HITS.set(0);
        OutboundHttpExecutor executor = new OutboundHttpExecutor(clientContext.getSocketFactory());
        OutboundTarget target = new OutboundTarget(
                URI.create("https://pinned.invalid:" + port + "/redirect"),
                "pinned.invalid", port, List.of(InetAddress.getByName("127.0.0.1")), false);

        try (OutboundHttpResponse response = executor.execute(target, "GET", Map.of(), null,
                Duration.ofSeconds(3), Duration.ofSeconds(3))) {
            assertEquals(302, response.statusCode());
        }
        assertEquals(0, FINAL_HITS.get(), "a redirect must be returned, not followed");
    }

    @Test
    void plainHttpToANonLoopbackTargetFailsClosed() {
        OutboundTarget target = new OutboundTarget(URI.create("http://example.com/v1"),
                "example.com", 80, List.of(), false);
        OutboundHttpExecutor executor = new OutboundHttpExecutor();

        assertThrows(IOException.class, () -> executor.execute(target, "GET", Map.of(), null,
                Duration.ofSeconds(1), Duration.ofSeconds(1)));
    }

    @Test
    void directHostnameAndUnpinnedTlsPathsFailClosed() throws Exception {
        OutboundTarget target = target("pinned.invalid");
        PinnedSslSocketFactory factory = new PinnedSslSocketFactory(target,
                (javax.net.ssl.SSLSocketFactory) javax.net.ssl.SSLSocketFactory.getDefault(),
                1000, () -> { });

        assertThrows(IOException.class,
                () -> factory.createSocket("pinned.invalid", 443));
        assertThrows(IOException.class,
                () -> factory.createSocket(new Socket(), "pinned.invalid", 443, true));
    }

    @Test
    void loopbackHttpUsesThePinnedAddressWithoutResolvingTheUrlHost() throws Exception {
        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/models", exchange -> respond(exchange, 200, "{\"data\":[]}"));
        http.start();
        int httpPort = http.getAddress().getPort();
        try {
            OutboundTarget target = new OutboundTarget(
                    URI.create("http://never-resolves.invalid:" + httpPort + "/models"),
                    "never-resolves.invalid", httpPort, List.of(address()), true);
            try (OutboundHttpResponse response = new OutboundHttpExecutor().execute(
                    target, "GET", Map.of(), null,
                    Duration.ofSeconds(3), Duration.ofSeconds(3))) {
                assertEquals(200, response.statusCode());
            }
        } finally {
            http.stop(0);
        }
    }

    @Test
    void readTimeoutIsEnforced() throws Exception {
        OutboundTarget target = new OutboundTarget(
                URI.create("https://pinned.invalid:" + port + "/slow"),
                "pinned.invalid", port, List.of(address()), false);

        assertThrows(SocketTimeoutException.class,
                () -> new OutboundHttpExecutor(clientContext.getSocketFactory()).execute(
                        target, "GET", Map.of(), null,
                        Duration.ofSeconds(1), Duration.ofMillis(200)));
    }

    private static OutboundTarget target(String host) throws Exception {
        return new OutboundTarget(URI.create("https://" + host + ":" + port + "/models"),
                host, port, List.of(address()), false);
    }

    private static InetAddress address() throws Exception {
        return InetAddress.getByName("127.0.0.1");
    }

    private static String read(OutboundHttpResponse response) throws IOException {
        return new String(response.body().readAllBytes(), StandardCharsets.UTF_8);
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static void generateCertificate(Path path) throws Exception {
        Path keytool = Path.of(System.getProperty("java.home"), "bin",
                isWindows() ? "keytool.exe" : "keytool");
        List<String> command = List.of(
                keytool.toString(), "-genkeypair", "-alias", "pinned",
                "-keyalg", "RSA", "-keysize", "2048",
                "-validity", "1", "-dname", "CN=pinned.invalid",
                "-ext", "SAN=dns:pinned.invalid,dns:localhost,ip:127.0.0.1",
                "-keystore", path.toString(), "-storetype", "PKCS12",
                "-storepass", PASSWORD, "-keypass", PASSWORD, "-noprompt");
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(process.waitFor() == 0, "keytool failed: " + output);
    }

    private static KeyStore loadKeyStore() throws Exception {
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        try (InputStream input = Files.newInputStream(keyStorePath)) {
            keyStore.load(input, PASSWORD.toCharArray());
        }
        return keyStore;
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }
}
