package com.cc01cc.p.xihe.cp.provider;

import com.cc01cc.p.xihe.cp.egress.OutboundHttpExecutor;
import com.cc01cc.p.xihe.cp.egress.OutboundHttpResponse;
import com.cc01cc.p.xihe.cp.egress.OutboundUrlPolicy;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ProviderOutboundRedirectTest {

    @Test
    void redirectIsReturnedAsAStatusAndNeverFollowed() throws Exception {
        AtomicInteger redirectedRequests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/models", exchange -> {
            exchange.getResponseHeaders().add("Location", "/secret");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/secret", exchange -> {
            redirectedRequests.incrementAndGet();
            byte[] body = "{\"data\":[]}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (var output = exchange.getResponseBody()) {
                output.write(body);
            }
        });
        server.start();
        try {
            OutboundUrlPolicy policy = new OutboundUrlPolicy("127.0.0.1", true, false);
            ProviderEndpointProfile profile = ProviderEndpointProfile.resolve(
                    policy, "http://127.0.0.1:" + server.getAddress().getPort() + "/models",
                    "endpoint");

            OutboundHttpResponse response = new OutboundHttpExecutor().execute(
                    profile.target(), "GET", Map.of(), null,
                    Duration.ofSeconds(2), Duration.ofSeconds(2));
            assertEquals(302, response.statusCode());
            response.body().close();
            assertEquals(0, redirectedRequests.get());
        } finally {
            server.stop(0);
        }
    }
}
