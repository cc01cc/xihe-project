package com.cc01cc.p.xihe.cp.egress;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocketFactory;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.http.HttpConnectTimeoutException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The single CP egress transport for provider verify, discovery, chat dispatch
 * and embedding dispatch.
 *
 * <p>Every request is direct ({@link Proxy#NO_PROXY}), non-redirecting,
 * non-caching and bounded by connect/read timeouts. HTTPS requests install a
 * {@link PinnedSslSocketFactory}, so the TCP connection is made to the address
 * set validated by {@link OutboundUrlPolicy}; the URL host is retained only for
 * SNI and certificate verification. Plain HTTP is accepted only for an explicit
 * loopback target, because it has no TLS layer to pin.</p>
 */
@Component
public class OutboundHttpExecutor {

    private final SSLSocketFactory tlsFactory;
    private final AtomicInteger pinnedSocketCreations = new AtomicInteger();

    @Autowired
    public OutboundHttpExecutor() {
        this((SSLSocketFactory) SSLSocketFactory.getDefault());
    }

    OutboundHttpExecutor(SSLSocketFactory tlsFactory) {
        if (tlsFactory == null) {
            throw new IllegalArgumentException("TLS socket factory is required");
        }
        this.tlsFactory = tlsFactory;
    }

    /**
     * Execute one request and return the response without buffering its body.
     *
     * @throws HttpConnectTimeoutException when the TCP connect itself timed out,
     *                                     preserving the dispatcher's retry gate
     */
    public OutboundHttpResponse execute(OutboundTarget target, String method,
                                        Map<String, String> headers, byte[] body,
                                        Duration connectTimeout, Duration readTimeout)
            throws IOException, InterruptedException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedException("outbound request interrupted before connect");
        }
        if (target == null || target.uri() == null) {
            throw new IOException("outbound target is required");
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

        URL url = target.uri().toURL();
        HttpURLConnection connection = (HttpURLConnection) url.openConnection(proxyFor(target));
        int connectMillis = toTimeoutMillis(connectTimeout, "connect timeout");
        int readMillis = toTimeoutMillis(readTimeout, "read timeout");
        connection.setConnectTimeout(connectMillis);
        connection.setReadTimeout(readMillis);
        connection.setInstanceFollowRedirects(false);
        connection.setUseCaches(false);
        connection.setRequestMethod(method == null ? "GET" : method);
        if (headers != null) {
            headers.forEach(connection::setRequestProperty);
        }
        connection.setRequestProperty("Connection", "close");
        if ("https".equalsIgnoreCase(scheme)) {
            ((HttpsURLConnection) connection).setSSLSocketFactory(
                    new PinnedSslSocketFactory(target, tlsFactory, connectMillis,
                            pinnedSocketCreations::incrementAndGet));
        }
        if (body != null) {
            connection.setDoOutput(true);
            connection.setFixedLengthStreamingMode(body.length);
        }

        try {
            connect(connection);
        } catch (SocketTimeoutException timeout) {
            connection.disconnect();
            throw new HttpConnectTimeoutException("outbound connect timed out");
        } catch (IOException failure) {
            connection.disconnect();
            throw failure;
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
            throw failure;
        }

        InputStream stream;
        try {
            stream = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
        } catch (IOException failure) {
            connection.disconnect();
            throw failure;
        }
        if (stream == null) {
            stream = InputStream.nullInputStream();
        }
        InputStream bodyStream = new ConnectionInputStream(stream, connection);
        return new OutboundHttpResponse(status, connection.getHeaderFields(), bodyStream);
    }

    int pinnedSocketCreations() {
        return pinnedSocketCreations.get();
    }

    /**
     * HTTP has no TLS socket factory to pin the validated DNS answer. A direct
     * loopback connection would let HttpURLConnection resolve the URL host a
     * second time. Route the only permitted plain-HTTP form (explicit loopback)
     * through a one-hop proxy that connects to the already-validated address.
     */
    private static Proxy proxyFor(OutboundTarget target) throws IOException {
        if (!"http".equalsIgnoreCase(target.uri().getScheme()) || !target.loopback()) {
            return Proxy.NO_PROXY;
        }
        if (!target.hasAddresses()) {
            throw new IOException("loopback target has no validated address");
        }
        return new Proxy(Proxy.Type.HTTP,
                new InetSocketAddress(target.addresses().getFirst(), target.port()));
    }

    private static void connect(HttpURLConnection connection) throws IOException {
        connection.connect();
    }

    private static int toTimeoutMillis(Duration timeout, String field) throws IOException {
        if (timeout == null) {
            throw new IOException(field + " is required");
        }
        long millis = timeout.toMillis();
        if (millis < 1 || millis > Integer.MAX_VALUE) {
            throw new IOException(field + " is out of range");
        }
        return (int) millis;
    }

    private static final class ConnectionInputStream extends FilterInputStream {

        private final HttpURLConnection connection;

        private ConnectionInputStream(InputStream input, HttpURLConnection connection) {
            super(input);
            this.connection = connection;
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
