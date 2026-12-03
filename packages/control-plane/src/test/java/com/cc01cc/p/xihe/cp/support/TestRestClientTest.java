package com.cc01cc.p.xihe.cp.support;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.HttpServerErrorException;

class TestRestClientTest {

    private HttpServer server;
    private TestRestClient client;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/client-error", exchange -> respond(exchange, 403, "denied"));
        server.createContext("/server-error", exchange -> respond(exchange, 503, "unavailable"));
        server.start();

        client = new TestRestClient();
        client.setFailOnServerErrorsOnly();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void clientErrorsReturnResponseEntityForAssertions() {
        ResponseEntity<String> response = client.getForEntity(url("/client-error"), String.class);

        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
        assertEquals("denied", response.getBody());
    }

    @Test
    void serverErrorsStillThrow() {
        HttpServerErrorException error = assertThrows(HttpServerErrorException.class,
                () -> client.getForEntity(url("/server-error"), String.class));

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, error.getStatusCode());
        assertEquals("unavailable", error.getResponseBodyAsString());
    }

    private String url(String path) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + path;
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=UTF-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }
}
