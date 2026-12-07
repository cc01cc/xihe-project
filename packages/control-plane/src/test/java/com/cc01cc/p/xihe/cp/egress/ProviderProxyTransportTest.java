package com.cc01cc.p.xihe.cp.egress;

import com.cc01cc.p.xihe.cp.credentials.CredentialEnvelope;
import com.cc01cc.p.xihe.cp.entity.Credential;
import com.cc01cc.p.xihe.cp.egress.OutboundHttpExecutor.ProxyCredentials;
import com.cc01cc.p.xihe.cp.egress.OutboundHttpExecutor.ProxyRoute;
import com.cc01cc.p.xihe.cp.proxy.ProxyExitKind;
import com.cc01cc.p.xihe.cp.proxy.ProxyLayerPolicy;
import com.cc01cc.p.xihe.cp.proxy.ProxyProblem;
import com.cc01cc.p.xihe.cp.proxy.ProxyPolicyResolver;
import com.cc01cc.p.xihe.cp.proxy.ProxyProtocol;
import com.cc01cc.p.xihe.cp.proxy.ProxyRegistryEntry;
import com.cc01cc.p.xihe.cp.proxy.ProxyRegistryService;
import com.cc01cc.p.xihe.cp.proxy.ProxySelection;
import com.cc01cc.p.xihe.cp.repository.CredentialRepository;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ProviderProxyTransportTest {

    private static final String PASSWORD = "changeit";
    private static final AtomicInteger SERVER_HITS = new AtomicInteger();

    private static Path keyStorePath;
    private static HttpsServer server;
    private static SSLContext clientContext;
    private static int port;

    @BeforeAll
    static void startTlsServer() throws Exception {
        keyStorePath = Files.createTempDirectory("provider-proxy-egress-").resolve("test.p12");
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
        server.createContext("/models", exchange -> {
            SERVER_HITS.incrementAndGet();
            respond(exchange, 200, "{\"data\":[]}");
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
    void directSelectionKeepsPinnedTransportAndDoesNotConsultProxyResolver() throws Exception {
        AtomicBoolean resolverCalled = new AtomicBoolean();
        OutboundHttpExecutor executor = new OutboundHttpExecutor(
                clientContext.getSocketFactory(),
                selection -> {
                    resolverCalled.set(true);
                    return ProxyRoute.directValue();
                });

        assertTrue(get(executor, target("pinned.invalid"), ProxySelection.directValue())
                .contains("\"data\""));
        assertFalse(resolverCalled.get());
        assertTrue(executor.pinnedSocketCreations() > 0);
    }

    @Test
    void connectProxyReceivesValidatedIpAndTlsVerifiesOriginalHost() throws Exception {
        try (HttpProxy proxy = new HttpProxy(false, null)) {
            OutboundHttpExecutor executor = new OutboundHttpExecutor(
                    clientContext.getSocketFactory(),
                    selection -> new ProxyRoute("corp", "127.0.0.1", proxy.port(),
                            ProxyProtocol.CONNECT, List.of(), new ProxyCredentials("alice", "secret")));

            assertTrue(get(executor, target("pinned.invalid"), ProxySelection.of("corp"))
                    .contains("\"data\""));
            assertEquals("CONNECT 127.0.0.1:" + port + " HTTP/1.1", proxy.requestLine);
            assertFalse(proxy.requestLine.contains("pinned.invalid"));
            assertEquals(basic("alice", "secret"), proxy.proxyAuthorization);
        }
    }

    @Test
    void connectProxyStillRejectsTlsForAnotherHost() throws Exception {
        try (HttpProxy proxy = new HttpProxy(false, null)) {
            OutboundHttpExecutor executor = new OutboundHttpExecutor(
                    clientContext.getSocketFactory(),
                    selection -> new ProxyRoute("corp", "127.0.0.1", proxy.port(),
                            ProxyProtocol.CONNECT, List.of(), null));

            assertThrows(IOException.class, () -> executor.execute(
                    target("wrong.invalid"), ProxySelection.of("corp"), "GET", Map.of(), null,
                    Duration.ofSeconds(3), Duration.ofSeconds(3)));
            assertEquals("CONNECT 127.0.0.1:" + port + " HTTP/1.1", proxy.requestLine);
        }
    }

    @Test
    void proxyAuthFailureHasDedicatedCodeAndRedactsCredential() throws Exception {
        try (HttpProxy proxy = new HttpProxy(true, basic("other", "value"))) {
            OutboundHttpExecutor executor = new OutboundHttpExecutor(
                    clientContext.getSocketFactory(),
                    selection -> new ProxyRoute("corp", "127.0.0.1", proxy.port(),
                            ProxyProtocol.CONNECT, List.of(),
                            new ProxyCredentials("alice", "super-secret")));

            OutboundHttpExecutor.ProviderProxyException failure = assertThrows(
                    OutboundHttpExecutor.ProviderProxyException.class,
                    () -> executor.execute(target("pinned.invalid"), ProxySelection.of("corp"),
                            "GET", Map.of(), null, Duration.ofSeconds(3), Duration.ofSeconds(3)));
            assertEquals(OutboundHttpExecutor.PROVIDER_PROXY_AUTH_FAILED,
                    failure.errorCode());
            assertFalse(failure.toString().contains("super-secret"));
            assertFalse(failure.toString().contains("alice"));
            assertEquals(basic("alice", "super-secret"), proxy.proxyAuthorization);
        }
    }

    @Test
    void socks5ReceivesValidatedIpWithoutHostname() throws Exception {
        try (Socks5Proxy proxy = new Socks5Proxy()) {
            OutboundHttpExecutor executor = new OutboundHttpExecutor(
                    clientContext.getSocketFactory(),
                    selection -> new ProxyRoute("corp", "127.0.0.1", proxy.port(),
                            ProxyProtocol.SOCKS5, List.of(), null));

            assertTrue(get(executor, target("pinned.invalid"), ProxySelection.of("corp"))
                    .contains("\"data\""));
            assertEquals(1, proxy.addressType);
            assertEquals("127.0.0.1", proxy.connectedAddress);
            assertEquals(port, proxy.connectedPort);
        }
    }

    @Test
    void proxyConnectFailureHasDedicatedCode() throws Exception {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            closedPort = socket.getLocalPort();
        }
        OutboundHttpExecutor executor = new OutboundHttpExecutor(
                clientContext.getSocketFactory(),
                selection -> new ProxyRoute("down", "127.0.0.1", closedPort,
                        ProxyProtocol.CONNECT, List.of(), null));

        OutboundHttpExecutor.ProviderProxyException failure = assertThrows(
                OutboundHttpExecutor.ProviderProxyException.class,
                () -> executor.execute(target("pinned.invalid"), ProxySelection.of("down"),
                        "GET", Map.of(), null, Duration.ofMillis(500), Duration.ofMillis(500)));
        assertEquals(OutboundHttpExecutor.PROVIDER_PROXY_CONNECT_FAILED, failure.errorCode());
    }

    @Test
    void noProxyMatchFallsBackToDirectPinnedTransport() throws Exception {
        try (HttpProxy proxy = new HttpProxy(false, null)) {
            OutboundHttpExecutor executor = new OutboundHttpExecutor(
                    clientContext.getSocketFactory(),
                    selection -> new ProxyRoute("corp", "127.0.0.1", proxy.port(),
                            ProxyProtocol.CONNECT, List.of("pinned.invalid"), null));

            get(executor, target("pinned.invalid"), ProxySelection.of("corp"));
            assertEquals(0, proxy.connections.get());
        }
    }

    @Test
    void unknownAndNonTunnelProxySelectionsAreRejected() {
        ProxyRegistryService registry = mock(ProxyRegistryService.class);
        CredentialEnvelope envelope = mock(CredentialEnvelope.class);
        CredentialRepository credentials = mock(CredentialRepository.class);
        when(registry.requireEnabled("missing", ProxyExitKind.PROVIDER_CONNECTION))
                .thenThrow(ProxyProblem.notFound("missing"));
        OutboundHttpExecutor.ProviderProxyException missing = assertThrows(
                OutboundHttpExecutor.ProviderProxyException.class,
                () -> OutboundHttpExecutor.resolveRegistryProxy(
                        ProxySelection.of("missing"), registry, envelope, credentials));
        assertEquals(OutboundHttpExecutor.PROVIDER_PROXY_NOT_ALLOWED, missing.errorCode());

        ProxyRegistryEntry entry = entry("plain", "http", null);
        when(registry.requireEnabled("plain", ProxyExitKind.PROVIDER_CONNECTION))
                .thenReturn(entry);
        OutboundHttpExecutor.ProviderProxyException unsupported = assertThrows(
                OutboundHttpExecutor.ProviderProxyException.class,
                () -> OutboundHttpExecutor.resolveRegistryProxy(
                        ProxySelection.of("plain"), registry, envelope, credentials));
        assertEquals(OutboundHttpExecutor.PROVIDER_PROXY_PROTOCOL_UNSUPPORTED,
                unsupported.errorCode());
    }

    @Test
    void registryCredentialReferenceIsResolvedByCredentialManager() throws Exception {
        ProxyRegistryService registry = mock(ProxyRegistryService.class);
        CredentialEnvelope envelope = mock(CredentialEnvelope.class);
        CredentialRepository credentials = mock(CredentialRepository.class);
        UUID credentialId = UUID.randomUUID();
        ProxyRegistryEntry entry = entry("corp", "connect", credentialId);
        when(registry.requireEnabled("corp", ProxyExitKind.PROVIDER_CONNECTION))
                .thenReturn(entry);
        Credential credential = new Credential();
        credential.setKind(Credential.KIND_KEY_PAIR);
        credential.setStatus(Credential.STATUS_ACTIVE);
        when(credentials.findByIdAndDeletedAtIsNull(credentialId))
                .thenReturn(Optional.of(credential));
        when(envelope.decrypt(credential))
                .thenReturn("{\"accessKey\":\"alice\",\"secretKey\":\"s3cret\"}");

        ProxyRoute resolved = OutboundHttpExecutor.resolveRegistryProxy(
                ProxySelection.of("corp"), registry, envelope, credentials);

        assertEquals("alice", resolved.credentials().username());
        assertEquals("s3cret", resolved.credentials().password());
        assertFalse(resolved.credentials().toString().contains("s3cret"));
    }

    @Test
    void frozenSelectionSurvivesRegistryDefaultChange() throws Exception {
        AtomicReference<String> observedSelection = new AtomicReference<>();
        ProxySelection frozen = ProxyPolicyResolver.freeze(ProxyPolicyResolver.resolve(
                ProxyLayerPolicy.instance(ProxySelection.of("first"), true,
                        List.of("first", "second")), null, null, true));
        try (HttpProxy proxy = new HttpProxy(false, null)) {
            OutboundHttpExecutor executor = new OutboundHttpExecutor(
                    clientContext.getSocketFactory(),
                    selection -> {
                        observedSelection.set(selection.wireValue());
                        return new ProxyRoute("first", "127.0.0.1", proxy.port(),
                                ProxyProtocol.CONNECT, List.of(), null);
                    });

            get(executor, target("pinned.invalid"), frozen);
            ProxySelection changedDefault = ProxyPolicyResolver.freeze(ProxyPolicyResolver.resolve(
                    ProxyLayerPolicy.instance(ProxySelection.of("second"), true,
                            List.of("first", "second")), null, null, true));
            get(executor, target("pinned.invalid"), frozen);

            assertEquals("proxy:first", observedSelection.get());
            assertEquals("proxy:first", frozen.wireValue());
            assertEquals("proxy:second", changedDefault.wireValue());
        }
    }

    private static ProxyRegistryEntry entry(
            String key, String protocol, UUID credentialId) {
        ProxyRegistryEntry entry = new ProxyRegistryEntry();
        entry.setProxyKey(key);
        entry.setHost("127.0.0.1");
        entry.setPort(8080);
        entry.setProtocol(protocol);
        entry.setExitKind(ProxyExitKind.PROVIDER_CONNECTION.wireName());
        entry.setCredentialId(credentialId);
        return entry;
    }

    private static String get(
            OutboundHttpExecutor executor, OutboundTarget target, ProxySelection selection)
            throws Exception {
        try (OutboundHttpResponse response = executor.execute(
                target, selection, "GET", Map.of(), null,
                Duration.ofSeconds(3), Duration.ofSeconds(3))) {
            assertEquals(200, response.statusCode());
            return new String(response.body().readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static OutboundTarget target(String host) throws Exception {
        return new OutboundTarget(URI.create("https://" + host + ":" + port + "/models"),
                host, port, List.of(InetAddress.getByName("127.0.0.1")), false);
    }

    private static String basic(String username, String password) {
        return "Basic " + Base64.getEncoder().encodeToString(
                (username + ":" + password).getBytes(StandardCharsets.UTF_8));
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
                System.getProperty("os.name", "").toLowerCase().contains("win")
                        ? "keytool.exe" : "keytool");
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

    private abstract static class TcpProxy implements AutoCloseable {
        protected final ServerSocket server;
        private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
        private volatile boolean closed;
        protected final AtomicInteger connections = new AtomicInteger();

        TcpProxy() throws IOException {
            server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            Thread.ofVirtual().name("provider-proxy-accept").start(this::acceptLoop);
        }

        int port() {
            return server.getLocalPort();
        }

        private void acceptLoop() {
            while (!closed) {
                try {
                    Socket socket = server.accept();
                    workers.submit(() -> handle(socket));
                } catch (IOException stopped) {
                    if (!closed) {
                        throw new IllegalStateException(stopped);
                    }
                }
            }
        }

        protected abstract void handle(Socket socket);

        @Override
        public void close() throws IOException {
            closed = true;
            server.close();
            workers.shutdownNow();
        }
    }

    private static final class HttpProxy extends TcpProxy {
        private final boolean requireAuth;
        private final String expectedAuthorization;
        private volatile String requestLine = "";
        private volatile String proxyAuthorization;

        HttpProxy(boolean requireAuth, String expectedAuthorization) throws IOException {
            this.requireAuth = requireAuth;
            this.expectedAuthorization = expectedAuthorization;
        }

        @Override
        protected void handle(Socket socket) {
            connections.incrementAndGet();
            try (socket) {
                String head = readHead(socket.getInputStream());
                String[] lines = head.split("\r\n");
                requestLine = lines.length == 0 ? "" : lines[0];
                proxyAuthorization = header(lines, "proxy-authorization");
                if (requireAuth && !expectedAuthorization.equals(proxyAuthorization)) {
                    writeHead(socket.getOutputStream(), "407 Proxy Authentication Required");
                    return;
                }
                if (!requestLine.startsWith("CONNECT ")) {
                    writeHead(socket.getOutputStream(), "400 Bad Request");
                    return;
                }
                String[] parts = requestLine.split(" ", 3);
                InetSocketAddress destination = parseAuthority(parts[1]);
                try (Socket upstream = new Socket()) {
                    upstream.connect(destination, 3000);
                    writeHead(socket.getOutputStream(), "200 Connection Established");
                    relay(socket, upstream);
                }
            } catch (IOException | InterruptedException failure) {
                if (failure instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private static final class Socks5Proxy extends TcpProxy {
        private volatile int addressType = -1;
        private volatile String connectedAddress;
        private volatile int connectedPort;
        Socks5Proxy() throws IOException {
        }

        @Override
        protected void handle(Socket socket) {
            connections.incrementAndGet();
            try (socket) {
                DataInputStream input = new DataInputStream(socket.getInputStream());
                OutputStream output = socket.getOutputStream();
                assertEquals(5, input.readUnsignedByte());
                input.readNBytes(input.readUnsignedByte());
                output.write(new byte[]{5, 0});
                output.flush();
                assertEquals(5, input.readUnsignedByte());
                assertEquals(1, input.readUnsignedByte());
                input.readUnsignedByte();
                addressType = input.readUnsignedByte();
                byte[] address = input.readNBytes(
                        addressType == 1 ? 4 : addressType == 4 ? 16 : input.readUnsignedByte());
                connectedAddress = InetAddress.getByAddress(address).getHostAddress();
                connectedPort = input.readUnsignedShort();
                try (Socket upstream = new Socket(connectedAddress, connectedPort)) {
                    output.write(new byte[]{5, 0, 0, 1, 0, 0, 0, 0, 0, 0});
                    output.flush();
                    relay(socket, upstream);
                }
            } catch (IOException | InterruptedException failure) {
                if (failure instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private static String readHead(InputStream input) throws IOException {
        byte[] bytes = new byte[8192];
        int count = 0;
        while (count < bytes.length) {
            int next = input.read();
            if (next < 0) {
                break;
            }
            bytes[count++] = (byte) next;
            if (count >= 4 && bytes[count - 4] == '\r' && bytes[count - 3] == '\n'
                    && bytes[count - 2] == '\r' && bytes[count - 1] == '\n') {
                break;
            }
        }
        return new String(bytes, 0, count, StandardCharsets.ISO_8859_1);
    }

    private static String header(String[] lines, String name) {
        for (int index = 1; index < lines.length; index++) {
            int colon = lines[index].indexOf(':');
            if (colon > 0 && lines[index].substring(0, colon).trim()
                    .equalsIgnoreCase(name)) {
                return lines[index].substring(colon + 1).trim();
            }
        }
        return null;
    }

    private static InetSocketAddress parseAuthority(String authority) {
        int colon = authority.lastIndexOf(':');
        String host = authority.substring(0, colon);
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        return new InetSocketAddress(host, Integer.parseInt(authority.substring(colon + 1)));
    }

    private static void writeHead(OutputStream output, String status) throws IOException {
        output.write(("HTTP/1.1 " + status + "\r\nConnection: close\r\n\r\n")
                .getBytes(StandardCharsets.ISO_8859_1));
        output.flush();
    }

    private static void relay(Socket client, Socket upstream) throws InterruptedException {
        Thread request = Thread.ofVirtual().start(() -> copy(client, upstream));
        Thread response = Thread.ofVirtual().start(() -> copy(upstream, client));
        request.join();
        response.join();
    }

    private static void copy(Socket source, Socket destination) {
        try {
            InputStream input = source.getInputStream();
            OutputStream output = destination.getOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = input.read(buffer)) >= 0) {
                output.write(buffer, 0, read);
                output.flush();
            }
        } catch (IOException closed) {
            // The opposite half closing is the normal end of this bidirectional relay.
        }
    }
}
