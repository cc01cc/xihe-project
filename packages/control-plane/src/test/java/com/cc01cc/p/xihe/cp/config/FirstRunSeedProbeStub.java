package com.cc01cc.p.xihe.cp.config;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

final class FirstRunSeedProbeStub {
    private static final String PROBE_PATH = "/internal/v1/runtime/capabilities/direct-attach/probe";
    private final HttpServer server;
    private final AtomicBoolean available;
    private final AtomicInteger status = new AtomicInteger(200);
    private final String executionMode;
    private FirstRunSeedProbeStub(boolean available, String executionMode) {
        this.available = new AtomicBoolean(available);
        this.executionMode = executionMode;
        try {
            this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException failure) {
            throw new UncheckedIOException("cannot start the direct-attach probe stub", failure);
        }
        this.server.createContext(PROBE_PATH, exchange -> {
            byte[] body = body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status.get(), body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
            exchange.close();
        });
        this.server.start();
    }
    static FirstRunSeedProbeStub reportingAvailability(boolean available, String executionMode) {
        return new FirstRunSeedProbeStub(available, executionMode);
    }
    String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }
    void answerAvailable(boolean now) {
        available.set(now);
    }
    void answerStatus(int code) {
        status.set(code);
    }
    void stop() {
        server.stop(0);
    }
    private String body() {
        return "{\"contractVersion\":\"v1\",\"backendKind\":\"windows-mxc\",\"backendRevision\":\"builtin\","
                + "\"maturity\":\"experimental\",\"executionMode\":\"" + executionMode + "\","
                + "\"available\":" + available.get() + "}";
    }
}
