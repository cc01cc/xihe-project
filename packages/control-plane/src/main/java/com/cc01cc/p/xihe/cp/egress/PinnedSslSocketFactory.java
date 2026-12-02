package com.cc01cc.p.xihe.cp.egress;

import javax.net.ssl.SSLSocketFactory;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * HTTPS socket factory that connects the raw TCP socket to a previously
 * validated address, then lets the platform TLS factory wrap that exact socket.
 *
 * <p>{@code HttpsClient} first asks this factory for an unconnected socket,
 * then calls {@code connect()} with the URL host. The returned socket is
 * already connected to the pinned IP; its {@code connect()} override is a
 * no-op for the same port. TLS layering receives the original hostname, so SNI
 * and the default hostname verifier still validate the certificate against the
 * URL, not the IP.</p>
 */
final class PinnedSslSocketFactory extends SSLSocketFactory {

    private final OutboundTarget target;
    private final SSLSocketFactory delegate;
    private final int connectTimeoutMillis;
    private final Runnable onRawSocketCreation;

    PinnedSslSocketFactory(OutboundTarget target, SSLSocketFactory delegate,
                           int connectTimeoutMillis, Runnable onRawSocketCreation) {
        this.target = target;
        this.delegate = delegate;
        this.connectTimeoutMillis = Math.max(1, connectTimeoutMillis);
        this.onRawSocketCreation = onRawSocketCreation;
    }

    @Override
    public Socket createSocket() throws IOException {
        onRawSocketCreation.run();
        IOException lastFailure = null;
        long deadlineNanos = System.nanoTime() + connectTimeoutMillis * 1_000_000L;
        for (InetAddress address : target.addresses()) {
            int remainingMillis = remainingMillis(deadlineNanos);
            if (remainingMillis == 0) {
                throw new SocketTimeoutException("pinned connect timed out");
            }
            PinnedSocket socket = new PinnedSocket(target.port());
            try {
                socket.connect(new InetSocketAddress(address, target.port()), remainingMillis);
                return socket;
            } catch (IOException failure) {
                lastFailure = failure;
                closeQuietly(socket);
            }
        }
        if (lastFailure != null) {
            throw lastFailure;
        }
        throw new IOException("outbound target has no pinned addresses");
    }

    private static int remainingMillis(long deadlineNanos) {
        long remaining = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
        if (remaining <= 0) {
            return 0;
        }
        return (int) Math.min(Integer.MAX_VALUE, remaining);
    }

    @Override
    public Socket createSocket(Socket socket, String host, int port, boolean autoClose)
            throws IOException {
        if (!(socket instanceof PinnedSocket pinned) || !pinned.isConnected()) {
            throw new IOException("refusing to layer TLS over an unpinned socket");
        }
        if (port != target.port() || !target.host().equalsIgnoreCase(normalizeHost(host))) {
            throw new IOException("TLS layering target does not match the pinned endpoint");
        }
        return delegate.createSocket(socket, host, port, autoClose);
    }

    @Override
    public Socket createSocket(String host, int port) throws IOException {
        throw new IOException("direct hostname sockets are not allowed by the pinned transport");
    }

    @Override
    public Socket createSocket(String host, int port, InetAddress localHost, int localPort)
            throws IOException {
        throw new IOException("direct hostname sockets are not allowed by the pinned transport");
    }

    @Override
    public Socket createSocket(InetAddress host, int port) throws IOException {
        throw new IOException("direct address sockets are not allowed by the pinned transport");
    }

    @Override
    public Socket createSocket(InetAddress address, int port, InetAddress localAddress,
                               int localPort) throws IOException {
        throw new IOException("direct address sockets are not allowed by the pinned transport");
    }

    @Override
    public String[] getDefaultCipherSuites() {
        return delegate.getDefaultCipherSuites();
    }

    @Override
    public String[] getSupportedCipherSuites() {
        return delegate.getSupportedCipherSuites();
    }

    private static String normalizeHost(String host) {
        if (host == null) {
            return "";
        }
        String normalized = host.trim().toLowerCase(Locale.ROOT);
        if (normalized.startsWith("[") && normalized.endsWith("]")) {
            normalized = normalized.substring(1, normalized.length() - 1);
        }
        return normalized;
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // The next address is more useful than a close failure.
        }
    }

    /**
     * A socket already connected by {@link #createSocket()}. {@code NetworkClient}
     * calls {@code connect()} once more with the URL host; this override keeps
     * that call from throwing "already connected" and never resolves the host.
     */
    private static final class PinnedSocket extends Socket {

        private final int pinnedPort;

        private PinnedSocket(int pinnedPort) {
            super(Proxy.NO_PROXY);
            this.pinnedPort = pinnedPort;
        }

        @Override
        public void connect(SocketAddress endpoint, int timeout) throws IOException {
            if (isConnected()) {
                if (endpoint instanceof InetSocketAddress address
                        && address.getPort() != pinnedPort) {
                    throw new SocketException("connect port does not match the pinned target");
                }
                return;
            }
            super.connect(endpoint, timeout);
        }

        @Override
        public void connect(SocketAddress endpoint) throws IOException {
            connect(endpoint, 0);
        }
    }
}
