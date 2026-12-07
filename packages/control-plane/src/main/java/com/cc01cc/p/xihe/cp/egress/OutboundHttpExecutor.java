package com.cc01cc.p.xihe.cp.egress;
import com.cc01cc.p.xihe.cp.credentials.CredentialEnvelope;
import com.cc01cc.p.xihe.cp.entity.Credential;
import com.cc01cc.p.xihe.cp.proxy.ProxyExitKind;
import com.cc01cc.p.xihe.cp.proxy.ProxyNoProxyMatcher;
import com.cc01cc.p.xihe.cp.proxy.ProxyProtocol;
import com.cc01cc.p.xihe.cp.proxy.ProxyRegistryEntry;
import com.cc01cc.p.xihe.cp.proxy.ProxyRegistryService;
import com.cc01cc.p.xihe.cp.proxy.ProxySelection;
import com.cc01cc.p.xihe.cp.repository.CredentialRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocketFactory;
import java.io.DataInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.UnknownHostException;
import java.net.http.HttpConnectTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
/** CP egress transport; proxy tunnels receive only the locally validated IP. */
@Component
public class OutboundHttpExecutor {
    public static final String PROVIDER_PROXY_NOT_ALLOWED = "PROVIDER_PROXY_NOT_ALLOWED";
    public static final String PROVIDER_PROXY_PROTOCOL_UNSUPPORTED =
            "PROVIDER_PROXY_PROTOCOL_UNSUPPORTED";
    public static final String PROVIDER_PROXY_AUTH_FAILED = "PROVIDER_PROXY_AUTH_FAILED";
    public static final String PROVIDER_PROXY_CONNECT_FAILED = "PROVIDER_PROXY_CONNECT_FAILED";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_PROXY_RESPONSE_HEADER = 8192;
    private final SSLSocketFactory tlsFactory;
    private final ProxyRouteResolver proxyRoutes;
    private final AtomicInteger pinnedSocketCreations = new AtomicInteger();
    public OutboundHttpExecutor() {
        this(defaultTlsFactory(), OutboundHttpExecutor::registryUnavailable);
    }
    @Autowired
    public OutboundHttpExecutor(ProxyRegistryService registry, CredentialEnvelope credentials,
                                CredentialRepository credentialRepository) {
        this(defaultTlsFactory(), selection -> resolveRegistryProxy(
                selection, registry, credentials, credentialRepository));
    }
    OutboundHttpExecutor(SSLSocketFactory tlsFactory) {
        this(tlsFactory, OutboundHttpExecutor::registryUnavailable);
    }
    OutboundHttpExecutor(SSLSocketFactory tlsFactory, ProxyRouteResolver proxyRoutes) {
        if (tlsFactory == null) {
            throw new IllegalArgumentException("TLS socket factory is required");
        }
        this.tlsFactory = tlsFactory;
        this.proxyRoutes = proxyRoutes;
    }
    public OutboundHttpResponse execute(OutboundTarget target, String method,
                                        Map<String, String> headers, byte[] body,
                                        Duration connectTimeout, Duration readTimeout)
            throws IOException, InterruptedException {
        return execute(target, ProxySelection.directValue(), method, headers, body,
                connectTimeout, readTimeout);
    }
    /** Execute with the Run-frozen selection; this method never resolves a default. */
    public OutboundHttpResponse execute(OutboundTarget target, ProxySelection selection,
                                        String method, Map<String, String> headers, byte[] body,
                                        Duration connectTimeout, Duration readTimeout)
            throws IOException, InterruptedException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedException("outbound request interrupted before connect");
        }
        if (target == null || target.uri() == null) {
            throw new IOException("outbound target is required");
        }
        if (selection == null) {
            throw new IOException("provider proxy selection is required");
        }
        String scheme = target.uri().getScheme();
        if (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme)) {
            throw new IOException("unsupported outbound scheme");
        }
        if ("http".equalsIgnoreCase(scheme) && !target.loopback()) {
            throw new IOException("plain HTTP is allowed only for explicit loopback targets");
        }
        if ("https".equalsIgnoreCase(scheme) && !target.hasAddresses()) {
            throw new IOException("HTTPS target has no pinned addresses");
        }
        ProxyRoute route = selection.direct() ? ProxyRoute.directValue() : proxyRoutes.resolve(selection);
        boolean useProxy = !route.direct()
                && !ProxyNoProxyMatcher.matches(route.noProxy(), target.host());
        if (useProxy && !"https".equalsIgnoreCase(scheme)) {
            throw ProviderProxyException.protocolUnsupported(
                    "Provider proxy tunnels require an HTTPS target");
        }
        URL url = target.uri().toURL();
        HttpURLConnection connection = (HttpURLConnection) url.openConnection(proxyFor(target));
        int connectMillis = toTimeoutMillis(connectTimeout, "connect timeout");
        int readMillis = toTimeoutMillis(readTimeout, "read timeout");
        connection.setConnectTimeout(connectMillis);
        connection.setReadTimeout(readMillis);
        connection.setInstanceFollowRedirects(false);
        connection.setUseCaches(false);
        connection.setRequestMethod(method == null ? "GET" : method);
        java.util.Optional.ofNullable(headers).ifPresent(value -> value.forEach(connection::setRequestProperty));
        connection.setRequestProperty("Connection", "close");
        if ("https".equalsIgnoreCase(scheme)) {
            SSLSocketFactory factory = useProxy
                    ? new ProxyPinnedSslSocketFactory(target, route, tlsFactory, connectMillis,
                            pinnedSocketCreations::incrementAndGet)
                    : new PinnedSslSocketFactory(target, tlsFactory, connectMillis,
                            pinnedSocketCreations::incrementAndGet);
            ((HttpsURLConnection) connection).setSSLSocketFactory(factory);
        }
        if (body != null) {
            connection.setDoOutput(true);
            connection.setFixedLengthStreamingMode(body.length);
        }
        try {
            connection.connect();
        } catch (SocketTimeoutException timeout) {
            connection.disconnect();
            throw new HttpConnectTimeoutException("outbound connect timed out");
        } catch (IOException failure) {
            connection.disconnect();
            throw unwrapProxyFailure(failure);
        }
        if (body != null) {
            try (OutputStream out = connection.getOutputStream()) {
                out.write(body);
            } catch (IOException failure) {
                connection.disconnect();
                throw failure;
            }
        }
        int status;
        try {
            status = connection.getResponseCode();
        } catch (IOException failure) {
            connection.disconnect();
            throw unwrapProxyFailure(failure);
        }
        InputStream stream;
        try {
            stream = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
        } catch (IOException failure) {
            connection.disconnect();
            throw unwrapProxyFailure(failure);
        }
        stream = stream == null ? InputStream.nullInputStream() : stream;
        return new OutboundHttpResponse(status, connection.getHeaderFields(),
                new ConnectionInputStream(stream, connection));
    }
    int pinnedSocketCreations() { return pinnedSocketCreations.get(); }
    private static SSLSocketFactory defaultTlsFactory() { return (SSLSocketFactory) SSLSocketFactory.getDefault(); }
    private static ProxyRoute registryUnavailable(ProxySelection selection) throws ProviderProxyException { throw ProviderProxyException.notAllowed("proxy registry is unavailable"); }
    static ProxyRoute resolveRegistryProxy(ProxySelection selection, ProxyRegistryService registry, CredentialEnvelope envelope, CredentialRepository repository) throws ProviderProxyException {
        try {
            ProxyRegistryEntry entry = registry.requireEnabled(
                    selection.referencedKey(), ProxyExitKind.PROVIDER_CONNECTION);
            ProxyProtocol protocol = ProxyProtocol.parse(entry.getProtocol());
            if (protocol != ProxyProtocol.CONNECT && protocol != ProxyProtocol.SOCKS5) {
                throw ProviderProxyException.protocolUnsupported(
                        "Provider proxy protocol must be CONNECT or SOCKS5");
            }
            return new ProxyRoute(entry.getProxyKey(), entry.getHost(), entry.getPort(), protocol,
                    entry.getNoProxy(), proxyCredentials(entry.getCredentialId(), envelope, repository));
        } catch (ProviderProxyException failure) {
            throw failure;
        } catch (RuntimeException failure) {
            throw ProviderProxyException.notAllowed("proxy selection was rejected", failure);
        }
    }
    private static ProxyCredentials proxyCredentials(UUID credentialId, CredentialEnvelope envelope, CredentialRepository repository) throws ProviderProxyException {
        if (credentialId == null) {
            return null;
        }
        Credential credential = repository.findByIdAndDeletedAtIsNull(credentialId).orElse(null);
        if (credential == null) {
            throw ProviderProxyException.auth("proxy credential is unavailable");
        }
        if (!Credential.STATUS_ACTIVE.equals(credential.getStatus())
                || !Credential.KIND_KEY_PAIR.equals(credential.getKind())) {
            throw ProviderProxyException.auth("proxy credential must be an active key_pair");
        }
        try {
            JsonNode payload = JSON.readTree(envelope.decrypt(credential));
            JsonNode username = payload == null ? null : payload.get("accessKey");
            JsonNode password = payload == null ? null : payload.get("secretKey");
            if (username == null || username.isNull() || username.asText().isBlank()
                    || password == null || password.isNull() || password.asText().isBlank()) {
                throw ProviderProxyException.auth("proxy credential is incomplete");
            }
            return new ProxyCredentials(username.asText(), password.asText());
        } catch (ProviderProxyException failure) {
            throw failure;
        } catch (RuntimeException failure) {
            throw ProviderProxyException.auth("proxy credential could not be resolved");
        }
    }
    private static IOException unwrapProxyFailure(IOException failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof ProviderProxyException proxyFailure) {
                return proxyFailure;
            }
        }
        return failure;
    }
    private static Proxy proxyFor(OutboundTarget target) throws IOException {
        if (!"http".equalsIgnoreCase(target.uri().getScheme()) || !target.loopback()) {
            return Proxy.NO_PROXY;
        }
        if (!target.hasAddresses()) {
            throw new IOException("loopback target has no validated address");
        }
        return new Proxy(Proxy.Type.HTTP, new InetSocketAddress(target.addresses().getFirst(), target.port()));
    }
    private static int toTimeoutMillis(Duration timeout, String field) throws IOException {
        long millis = timeout == null ? -1 : timeout.toMillis(); if (millis < 1 || millis > Integer.MAX_VALUE) {
            throw new IOException(field + " is required and must be in range");
        }
        return (int) millis;
    }
    private static int remainingMillis(long deadlineNanos) {
        long remaining = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()); return remaining <= 0 ? 0 : (int) Math.min(Integer.MAX_VALUE, remaining);
    }
    private static String normalizeHost(String host) {
        String normalized = host == null ? "" : host.trim().toLowerCase(Locale.ROOT);
        normalized = normalized.startsWith("[") && normalized.endsWith("]")
                ? normalized.substring(1, normalized.length() - 1) : normalized;
        return normalized;
    }
    private static String authority(InetAddress address, int port) {
        String host = address.getHostAddress(); return (host.indexOf(':') >= 0 ? "[" + host + "]" : host) + ":" + port;
    }
    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // The next validated address is more useful than a close failure.
        }
    }
    public static final class ProviderProxyException extends IOException {
        private final String errorCode;
        private ProviderProxyException(String errorCode, String detail, Throwable cause) {
            super(detail, cause); this.errorCode = errorCode;
        }
        public String errorCode() { return errorCode; }
        static ProviderProxyException notAllowed(String detail) { return new ProviderProxyException(PROVIDER_PROXY_NOT_ALLOWED, detail, null); }
        static ProviderProxyException notAllowed(String detail, Throwable cause) { return new ProviderProxyException(PROVIDER_PROXY_NOT_ALLOWED, detail, cause); }
        static ProviderProxyException protocolUnsupported(String detail) { return new ProviderProxyException(PROVIDER_PROXY_PROTOCOL_UNSUPPORTED, detail, null); }
        static ProviderProxyException auth(String detail) { return new ProviderProxyException(PROVIDER_PROXY_AUTH_FAILED, detail, null); }
        static ProviderProxyException connect(String detail, IOException cause) { return new ProviderProxyException(PROVIDER_PROXY_CONNECT_FAILED, detail, cause); }
    }
    record ProxyCredentials(String username, String password) {
        String basicAuthorization() {
            return Base64.getEncoder().encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
        }
        @Override public String toString() { return "ProxyCredentials[redacted]"; }
    }
    record ProxyRoute(String proxyKey, String host, int port, ProxyProtocol protocol, List<String> noProxy, ProxyCredentials credentials) {
        static ProxyRoute directValue() { return new ProxyRoute(null, null, 0, null, List.of(), null); }
        boolean direct() { return protocol == null; }
    }
    @FunctionalInterface
    interface ProxyRouteResolver {
        ProxyRoute resolve(ProxySelection selection) throws ProviderProxyException;
    }
    private static final class ProxyPinnedSslSocketFactory extends SSLSocketFactory {
        private final OutboundTarget target;
        private final ProxyRoute route;
        private final SSLSocketFactory delegate;
        private final int connectTimeoutMillis;
        private final Runnable onRawSocketCreation;
        private ProxyPinnedSslSocketFactory(OutboundTarget target, ProxyRoute route,
                                            SSLSocketFactory delegate, int connectTimeoutMillis,
                                            Runnable onRawSocketCreation) {
            this.target = target; this.route = route; this.delegate = delegate;
            this.connectTimeoutMillis = Math.max(1, connectTimeoutMillis); this.onRawSocketCreation = onRawSocketCreation;
        }
        @Override
        public Socket createSocket() throws IOException {
            onRawSocketCreation.run();
            long deadlineNanos = System.nanoTime() + connectTimeoutMillis * 1_000_000L; IOException lastFailure = null;
            List<InetAddress> proxyAddresses;
            try {
                proxyAddresses = List.of(InetAddress.getAllByName(route.host()));
            } catch (UnknownHostException failure) {
                throw ProviderProxyException.connect("proxy host could not be resolved", failure);
            }
            for (InetAddress proxyAddress : proxyAddresses) {
                for (InetAddress targetAddress : target.addresses()) {
                    int remaining = remainingMillis(deadlineNanos);
                    if (remaining == 0) {
                        throw ProviderProxyException.connect("proxy connect timed out",
                                new SocketTimeoutException("proxy connect timed out"));
                    }
                    PinnedProxySocket socket = new PinnedProxySocket(target.port());
                    try {
                        socket.connect(new InetSocketAddress(proxyAddress, route.port()), remaining);
                        tunnel(socket, target, targetAddress, route);
                        return socket;
                    } catch (ProviderProxyException failure) {
                        closeQuietly(socket);
                        throw failure;
                    } catch (IOException failure) {
                        lastFailure = failure;
                        closeQuietly(socket);
                    }
                }
            }
            throw ProviderProxyException.connect("proxy connect failed",
                    lastFailure == null ? new ConnectException("proxy connect failed") : lastFailure);
        }
        @Override
        public Socket createSocket(Socket socket, String host, int port, boolean autoClose) throws IOException {
            if (!(socket instanceof PinnedProxySocket pinned) || !pinned.isConnected()
                    || port != target.port()
                    || !target.host().equalsIgnoreCase(normalizeHost(host))) {
                throw new IOException("TLS layering target does not match the pinned endpoint");
            }
            return delegate.createSocket(socket, host, port, autoClose);
        }
        @Override public Socket createSocket(String host, int port) throws IOException { throw directSocketRefused(); }
        @Override public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException { throw directSocketRefused(); }
        @Override public Socket createSocket(InetAddress host, int port) throws IOException { throw directSocketRefused(); }
        @Override public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort) throws IOException { throw directSocketRefused(); }
        @Override public String[] getDefaultCipherSuites() { return delegate.getDefaultCipherSuites(); }
        @Override public String[] getSupportedCipherSuites() { return delegate.getSupportedCipherSuites(); }
        private static IOException directSocketRefused() {
            return new IOException("direct sockets are not allowed by the pinned transport");
        }
    }
    private static void tunnel(PinnedProxySocket socket, OutboundTarget target,
                               InetAddress address, ProxyRoute route) throws IOException {
        if (route.protocol() == ProxyProtocol.SOCKS5) {
            socks5(socket, target, address, route.credentials());
        } else {
            connect(socket, target, address, route.credentials());
        }
    }
    private static void connect(PinnedProxySocket socket, OutboundTarget target,
                                InetAddress address, ProxyCredentials credentials)
            throws IOException {
        String authority = authority(address, target.port());
        StringBuilder request = new StringBuilder("CONNECT ").append(authority)
                .append(" HTTP/1.1\r\nHost: ").append(authority)
                .append("\r\nProxy-Connection: Keep-Alive\r\n");
        if (credentials != null) {
            request.append("Proxy-Authorization: Basic ")
                    .append(credentials.basicAuthorization()).append("\r\n");
        }
        OutputStream out = socket.getOutputStream();
        out.write(request.append("\r\n").toString().getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
        int status = readProxyStatus(socket.getInputStream());
        if (status == 407) {
            throw ProviderProxyException.auth("proxy authentication failed");
        }
        if (status < 200 || status >= 300) {
            throw ProviderProxyException.connect(
                    "proxy CONNECT failed", new ConnectException("proxy CONNECT failed"));
        }
    }
    private static int readProxyStatus(InputStream input) throws IOException {
        byte[] header = new byte[MAX_PROXY_RESPONSE_HEADER];
        int count = 0;
        while (count < header.length) {
            int next = input.read();
            if (next < 0) {
                throw ProviderProxyException.connect(
                        "proxy closed before CONNECT response", new ConnectException("proxy closed"));
            }
            header[count++] = (byte) next;
            if (count < 4 || header[count - 4] != '\r' || header[count - 3] != '\n'
                    || header[count - 2] != '\r' || header[count - 1] != '\n') {
                continue;
            }
            String response = new String(header, 0, count, StandardCharsets.ISO_8859_1);
            String[] parts = response.substring(0, response.indexOf("\r\n")).split(" ", 3);
            if (parts.length < 2) {
                break;
            }
            try {
                return Integer.parseInt(parts[1]);
            } catch (NumberFormatException invalid) {
                break;
            }
        }
        throw ProviderProxyException.connect("proxy returned an invalid CONNECT response",
                new ConnectException("invalid proxy response"));
    }
    private static void socks5(PinnedProxySocket socket, OutboundTarget target,
                               InetAddress address, ProxyCredentials credentials)
            throws IOException {
        DataInputStream input = new DataInputStream(socket.getInputStream());
        OutputStream output = socket.getOutputStream();
        output.write(credentials == null ? new byte[]{5, 1, 0} : new byte[]{5, 1, 2});
        output.flush();
        if (input.readUnsignedByte() != 5
                || input.readUnsignedByte() != (credentials == null ? 0 : 2)) {
            throw ProviderProxyException.auth("proxy SOCKS5 method was rejected");
        }
        if (credentials != null) {
            byte[] username = credentials.username().getBytes(StandardCharsets.UTF_8);
            byte[] password = credentials.password().getBytes(StandardCharsets.UTF_8);
            if (username.length > 255 || password.length > 255) {
                throw ProviderProxyException.auth("proxy SOCKS5 credentials are too long");
            }
            output.write(1);
            output.write(username.length);
            output.write(username);
            output.write(password.length);
            output.write(password);
            output.flush();
            if (input.readUnsignedByte() != 1 || input.readUnsignedByte() != 0) {
                throw ProviderProxyException.auth("proxy SOCKS5 authentication failed");
            }
        }
        byte[] rawAddress = address.getAddress();
        output.write(new byte[]{5, 1, 0, (byte) (rawAddress.length == 4 ? 1 : 4)});
        output.write(rawAddress);
        output.write((target.port() >>> 8) & 0xff);
        output.write(target.port() & 0xff);
        output.flush();
        int version = input.readUnsignedByte();
        int status = input.readUnsignedByte();
        input.readUnsignedByte();
        int boundType = input.readUnsignedByte();
        if (version != 5) {
            throw ProviderProxyException.connect("proxy SOCKS5 response was invalid",
                    new ConnectException("invalid SOCKS5 response"));
        }
        if (status != 0) {
            throw ProviderProxyException.connect("proxy SOCKS5 connect failed",
                    new ConnectException("SOCKS5 connect failed"));
        }
        if (boundType == 1) {
            input.readNBytes(4);
        } else if (boundType == 3) {
            input.readNBytes(input.readUnsignedByte());
        } else if (boundType == 4) {
            input.readNBytes(16);
        } else {
            throw ProviderProxyException.connect("proxy SOCKS5 address type was invalid",
                    new ConnectException("invalid SOCKS5 address type"));
        }
        input.readUnsignedShort();
    }
    private static final class PinnedProxySocket extends Socket {
        private final int targetPort;
        private PinnedProxySocket(int targetPort) { super(Proxy.NO_PROXY); this.targetPort = targetPort; }
        @Override
        public void connect(SocketAddress endpoint, int timeout) throws IOException {
            if (isConnected()) {
                if (endpoint instanceof InetSocketAddress address
                        && address.getPort() != targetPort) {
                    throw new SocketException("connect port does not match the pinned target");
                }
                return;
            }
            super.connect(endpoint, timeout);
        }
        @Override public void connect(SocketAddress endpoint) throws IOException { connect(endpoint, 0); }
    }
    private static final class ConnectionInputStream extends FilterInputStream {
        private final HttpURLConnection connection;
        private ConnectionInputStream(InputStream input, HttpURLConnection connection) {
            super(input); this.connection = connection;
        }
        @Override
        public void close() throws IOException {
            try {
                super.close();
            } finally {
                connection.disconnect();
            }
        }
    }
}
