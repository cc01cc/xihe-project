package com.cc01cc.p.xihe.cp.rag;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.EmbeddingProfileService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RagEmbeddingClientTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final AtomicReference<String> requestBody = new AtomicReference<>();
    private HttpServer server;
    private RagEmbeddingClient client;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/agent/rag/embed", this::embed);
        server.start();
        client = new RagEmbeddingClient(
                objectMapper,
                "http://127.0.0.1:" + server.getAddress().getPort(),
                "service-token",
                HttpClient.newHttpClient());
    }

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void sendsTheFrozenEmbedOnlyBodyAndReturnsVectors() {
        List<float[]> vectors = client.embed(profile(), "lease-one", List.of("alpha", "beta"));

        assertEquals(2, vectors.size());
        assertEquals(768, vectors.get(0).length);
        JsonNode body = read(requestBody.get());
        assertEquals("lease-one", body.path("embeddingCredentialLease").asText());
        assertEquals(2, body.path("texts").size());
        assertEquals("tongyi-embedding-vision-flash-2026-03-06",
                body.path("embeddingProfile").path("modelId").asText());
    }

    @Test
    void providerFailureKeepsAStableSafeCodeAndNeverEchoesBody() {
        server.removeContext("/internal/v1/agent/rag/embed");
        server.createContext("/internal/v1/agent/rag/embed", exchange ->
                respond(exchange, 503, "{\"code\":\"EMBEDDING_PROVIDER_UNAVAILABLE\","
                        + "\"detail\":\"secret-value\"}"));

        CpApiException failure = assertThrows(CpApiException.class,
                () -> client.embed(profile(), "lease-one", List.of("alpha")));

        assertEquals(502, failure.getStatus().value());
        assertEquals("EMBEDDING_PROVIDER_UNAVAILABLE", failure.getCode());
        assertTrue(!failure.getMessage().contains("secret-value"));
    }

    @Test
    void vectorDimensionMismatchFailsClosed() {
        server.removeContext("/internal/v1/agent/rag/embed");
        server.createContext("/internal/v1/agent/rag/embed", exchange ->
                respond(exchange, 200, "{\"status\":\"ok\","
                        + "\"model\":\"tongyi-embedding-vision-flash-2026-03-06\","
                        + "\"dimension\":768,\"vectors\":[[1.0,2.0]]}"));

        CpApiException failure = assertThrows(CpApiException.class,
                () -> client.embed(profile(), "lease-one", List.of("alpha")));

        assertEquals("EMBEDDING_DIMENSION_MISMATCH", failure.getCode());
    }

    private void embed(HttpExchange exchange) throws IOException {
        requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        String authorization = exchange.getRequestHeaders().getFirst("Authorization");
        if (!"Bearer service-token".equals(authorization)) {
            respond(exchange, 401, "{\"code\":\"UNAUTHORIZED\"}");
            return;
        }
        StringBuilder vectors = new StringBuilder("[");
        for (int row = 0; row < 2; row++) {
            if (row > 0) {
                vectors.append(',');
            }
            vectors.append('[');
            for (int i = 0; i < 768; i++) {
                if (i > 0) {
                    vectors.append(',');
                }
                vectors.append(i == 0 ? "1.0" : "0.0");
            }
            vectors.append(']');
        }
        vectors.append(']');
        respond(exchange, 200, "{\"status\":\"ok\","
                + "\"model\":\"tongyi-embedding-vision-flash-2026-03-06\","
                + "\"dimension\":768,\"vectors\":" + vectors + "}");
    }

    private JsonNode read(String raw) {
        try {
            return objectMapper.readTree(raw);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static EmbeddingProfileService.ResolvedProfile profile() {
        UUID workspace = UUID.randomUUID();
        UUID user = UUID.randomUUID();
        return new EmbeddingProfileService.ResolvedProfile(
                workspace,
                user,
                "USER",
                user.toString(),
                UUID.randomUUID().toString(),
                "dashscope-qwen",
                "embedding-main",
                3,
                "dashscope-multimodal-embedding",
                1,
                "tongyi-embedding-vision-flash-2026-03-06",
                768,
                "user",
                "user",
                "profile");
    }
}
