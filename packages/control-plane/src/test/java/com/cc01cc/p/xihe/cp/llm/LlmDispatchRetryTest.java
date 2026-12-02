package com.cc01cc.p.xihe.cp.llm;

import com.cc01cc.p.xihe.cp.entity.ChatRun;
import com.cc01cc.p.xihe.cp.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.provider.ApiInputTypeService;
import com.cc01cc.p.xihe.cp.provider.ProviderConnectionService;
import com.cc01cc.p.xihe.cp.provider.ProviderCredentialAccess;
import com.cc01cc.p.xihe.cp.repository.ChatRunRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * task-1233: the three-condition retry gate, exercised at the dispatcher boundary with a local fake
 * provider. Plain JUnit + Mockito (no Spring context) so the card adds no test-context footprint.
 */
class LlmDispatchRetryTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long CONNECTION_REVISION = 5L;
    private static final String DELTA =
            "data: {\"choices\":[{\"delta\":{\"content\":\"hel\"}}]}\n\n";
    private static final String TAIL =
            "data: {\"choices\":[{\"delta\":{\"content\":\"lo\"}}],"
                    + "\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":6}}\n\n"
                    + "data: [DONE]\n\n";

    private final AtomicInteger hits = new AtomicInteger();
    private final List<String> seenSha = new CopyOnWriteArrayList<>();
    private volatile Consumer<HttpExchange> handler;
    private HttpServer provider;

    @AfterEach
    void stopProvider() {
        if (provider != null) {
            provider.stop(0);
        }
    }

    private String startProvider() throws IOException {
        provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        provider.createContext("/v1/chat/completions", exchange -> {
            hits.incrementAndGet();
            try {
                seenSha.add(sha256(exchange.getRequestBody().readAllBytes()));
                handler.accept(exchange);
            } catch (IOException failure) {
                throw new IllegalStateException(failure);
            }
        });
        provider.start();
        return "http://127.0.0.1:" + provider.getAddress().getPort() + "/v1";
    }

    /** Dispatcher + its mock recorder + the run it will resolve. */
    private record Harness(LlmDispatcher dispatcher, LlmDispatchRecorder recorder,
                           LlmDispatchRequest request) {}

    private Harness harness(String baseUrl, LlmRetrySettings settings) {
        ChatRun run = new ChatRun();
        run.setId(UUID.randomUUID());
        run.setSessionId(UUID.randomUUID().toString());
        run.setBranchId(UUID.randomUUID().toString());
        run.setUserId(UUID.randomUUID().toString());
        run.setWorkspaceId(UUID.randomUUID().toString());
        run.setIdempotencyKey(UUID.randomUUID().toString());
        run.setRequestHash("hash");
        run.setStatus("running");
        run.setProviderConnectionId(UUID.randomUUID().toString());
        run.setConnectionRevision(CONNECTION_REVISION);

        ProviderConnection connection = new ProviderConnection();
        connection.setId(UUID.fromString(run.getProviderConnectionId()));
        connection.setOwnerType(ProviderConnection.OWNER_USER);
        connection.setOwnerId(run.getUserId());
        connection.setProviderId("custom-openai-compatible");
        connection.setConnectionKey("k");
        connection.setLabel("fixture");
        connection.setApiTypeId("openai-chat-completions");
        connection.setApiTypeVersion(1);
        connection.setBaseUrl(baseUrl);
        connection.setEnabled(true);
        connection.setStatus(ProviderConnection.STATUS_READY);
        connection.setRevision(CONNECTION_REVISION);
        connection.setCredentialId(UUID.randomUUID());

        ChatRunRepository runs = mock(ChatRunRepository.class);
        when(runs.findById(run.getId())).thenReturn(Optional.of(run));
        ProviderConnectionService connections = mock(ProviderConnectionService.class);
        when(connections.requireUsableForOwner(anyString(), any(), any())).thenReturn(connection);
        ProviderCredentialAccess credentials = mock(ProviderCredentialAccess.class);
        when(credentials.decryptForDelivery(any())).thenReturn("fixture-token");
        ApiInputTypeService apiTypes = mock(ApiInputTypeService.class);
        when(apiTypes.require("openai-chat-completions", 1)).thenReturn(Map.of(
                "operation", "chat",
                "shape", "chat-completions",
                "path", "/chat/completions",
                "requiredBaseSuffix", "/v1",
                "authScheme", "bearer"));
        LlmDispatchRecorder recorder = mock(LlmDispatchRecorder.class);
        LlmDispatchResolver resolver = new LlmDispatchResolver(runs, connections, credentials,
                null, null, apiTypes, MAPPER,
                new com.cc01cc.p.xihe.cp.egress.OutboundUrlPolicy("", true));
        LlmDispatcher dispatcher = new LlmDispatcher(resolver, recorder, MAPPER, 10L, settings,
                new com.cc01cc.p.xihe.cp.egress.OutboundHttpExecutor());
        byte[] payload = payload();
        LlmDispatchRequest request = new LlmDispatchRequest(run.getId().toString(),
                "openai-chat-completions", 1, CONNECTION_REVISION,
                Base64.getEncoder().encodeToString(payload));
        return new Harness(dispatcher, recorder, request);
    }

    private record Captured(int attempts, List<Integer> attemptNumbers, List<String> outcomes,
                            List<byte[]> payloads) {}

    private static Captured capture(LlmDispatchRecorder recorder, int expected) {
        ArgumentCaptor<Integer> attempt = ArgumentCaptor.forClass(Integer.class);
        ArgumentCaptor<String> outcome = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<byte[]> payload = ArgumentCaptor.forClass(byte[].class);
        verify(recorder, times(expected)).recordAttempt(any(), anyString(), anyInt(), any(),
                payload.capture(), anyInt(), anyBoolean(), anyLong(), anyLong(), any(), anyString(),
                attempt.capture(), outcome.capture());
        return new Captured(expected, attempt.getAllValues(), outcome.getAllValues(),
                payload.getAllValues());
    }

    @Test
    void retriesOn429BeforeGenerationAndResendsIdenticalBytes() throws Exception {
        handler = exchange -> {
            try {
                if (hits.get() == 1) {
                    jsonError(exchange, 429, "{\"error\":\"rate_limited\"}", "0");
                } else {
                    sse(exchange, OK_STREAM, TAIL);
                }
            } catch (IOException failure) {
                throw new IllegalStateException(failure);
            }
        };
        Harness harness = harness(startProvider(), settings(3, 5000, 50, 200));
        List<Integer> statuses = new ArrayList<>();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        LlmDispatchResult result = harness.dispatcher().dispatch(harness.request(), statuses::add, out);

        assertEquals(200, result.httpStatus());
        assertEquals(200, statuses.get(0));
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("hel"));
        assertEquals(2, hits.get(), "429 must be retried exactly once here");
        Captured captured = capture(harness.recorder(), 2);
        assertEquals(List.of(1, 2), captured.attemptNumbers());
        assertEquals(List.of("http_429", "streamed"), captured.outcomes());
        assertEquals(sha256(captured.payloads().get(0)), sha256(captured.payloads().get(1)),
                "retry must resend the identical bytes");
        assertEquals(seenSha.get(0), seenSha.get(1), "provider saw the same bytes twice");
    }

    @Test
    void rejectsPrivateProviderAtDispatch() {
        Harness harness = harness("https://10.0.0.1/v1", settings(3, 5000, 50, 200));

        LlmDispatchException error = assertThrows(
                LlmDispatchException.class,
                () -> harness.dispatcher().dispatch(harness.request(), ignored -> { }, new ByteArrayOutputStream()));

        assertEquals("PROVIDER_BASE_URL_INVALID", error.code());
    }

    @Test
    void retriesOn5xxBeforeGeneration() throws Exception {
        handler = exchange -> {
            try {
                if (hits.get() == 1) {
                    jsonError(exchange, 503, "{\"error\":\"unavailable\"}", null);
                } else {
                    sse(exchange, OK_STREAM, TAIL);
                }
            } catch (IOException failure) {
                throw new IllegalStateException(failure);
            }
        };
        Harness harness = harness(startProvider(), settings(3, 5000, 50, 200));
        LlmDispatchResult result = harness.dispatcher().dispatch(
                harness.request(), status -> { }, new ByteArrayOutputStream());
        assertEquals(200, result.httpStatus());
        assertEquals(2, hits.get());
        assertEquals(List.of("http_503", "streamed"), capture(harness.recorder(), 2).outcomes());
    }

    @Test
    void neverRetriesAfterTheFirstByte() throws Exception {
        AtomicInteger rawHits = new AtomicInteger();
        try (ServerSocket rawProvider = new ServerSocket(0)) {
            Thread server = new Thread(() -> serveHalfStream(rawProvider, rawHits));
            server.start();
            Harness harness = harness("http://127.0.0.1:" + rawProvider.getLocalPort() + "/v1",
                    settings(3, 5000, 50, 200));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            assertThrows(IOException.class, () ->
                    harness.dispatcher().dispatch(harness.request(), status -> { }, out));
            server.join(5000);
            assertEquals(1, rawHits.get(), "a started stream must never be replayed");
            Captured captured = capture(harness.recorder(), 1);
            assertEquals(List.of("stream_aborted"), captured.outcomes());
            assertTrue(out.size() > 0, "the first delta reached the client before the abort");
        }
    }

    /**
     * The leak the three-condition gate exists to close: the request bytes left us and the provider
     * accepted the connection, but no response header ever arrived (it died mid-generation). The
     * client cannot tell "never dispatched" from "already billed", so we must not replay.
     *
     * <p>Before this card's fix the classifier keyed on "send() threw IOException" and recorded
     * {@code connect_failed}, which retried — a second connection for work the provider may already
     * have done. Measured on JDK 25: a dead port surfaces as {@code ConnectException}, an accepted
     * connection that dies without a header as {@code IOException("HTTP/1.1 header parser received
     * no bytes")}.</p>
     */
    @Test
    void neverRetriesOnceTheRequestWasWrittenEvenWithoutAResponseHeader() throws Exception {
        AtomicInteger rawHits = new AtomicInteger();
        try (ServerSocket rawProvider = new ServerSocket(0)) {
            Thread server = new Thread(() -> serveSilentDeath(rawProvider, rawHits));
            server.start();
            Harness harness = harness("http://127.0.0.1:" + rawProvider.getLocalPort() + "/v1",
                    settings(3, 5000, 50, 200));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            assertThrows(IOException.class, () ->
                    harness.dispatcher().dispatch(harness.request(), status -> { }, out));
            server.join(5000);
            assertEquals(1, rawHits.get(),
                    "a request that reached the provider must never be replayed");
            Captured captured = capture(harness.recorder(), 1);
            assertEquals(List.of("transport_failed"), captured.outcomes());
            assertEquals(0, out.size(), "nothing was relayed, yet we still must not retry");
        }
    }

    @Test
    void retriesConnectionFailuresBeforeAnyToken() throws Exception {
        int deadPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            deadPort = socket.getLocalPort();
        }
        Harness harness = harness("http://127.0.0.1:" + deadPort + "/v1", settings(3, 5000, 50, 200));
        long start = System.nanoTime();
        assertThrows(IOException.class, () -> harness.dispatcher().dispatch(
                harness.request(), status -> { }, new ByteArrayOutputStream()));
        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
        Captured captured = capture(harness.recorder(), 3);
        assertEquals(List.of("connect_failed", "connect_failed", "connect_failed"), captured.outcomes());
        assertEquals(List.of(1, 2, 3), captured.attemptNumbers());
        assertTrue(elapsedMs >= 120, "expected 50ms then 100ms backoff, got " + elapsedMs + "ms");
    }

    @Test
    void zeroBudgetCollapsesToSingleAttemptAndRelaysTheProviderError() throws Exception {
        handler = exchange -> {
            try {
                jsonError(exchange, 429, "{\"error\":\"rate_limited\"}", "0");
            } catch (IOException failure) {
                throw new IllegalStateException(failure);
            }
        };
        Harness harness = harness(startProvider(), settings(3, 0, 50, 200));
        List<Integer> statuses = new ArrayList<>();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        LlmDispatchResult result = harness.dispatcher().dispatch(harness.request(), statuses::add, out);
        assertEquals(429, result.httpStatus());
        assertEquals(List.of(429), statuses);
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("rate_limited"));
        assertEquals(1, hits.get(), "budget=0 must not retry");
        assertEquals(List.of("http_429"), capture(harness.recorder(), 1).outcomes());
    }

    private static LlmRetrySettings settings(int maxAttempts, long budgetMs, long initial, long max) {
        return new LlmRetrySettings(maxAttempts, budgetMs, initial, max, 2.0).normalized();
    }

    private static byte[] payload() {
        return ("{\"model\":\"wire-model\",\"stream\":true,"
                + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}")
                .getBytes(StandardCharsets.UTF_8);
    }

    private static final String OK_STREAM =
            "data: {\"choices\":[{\"delta\":{\"content\":\"hel\"}}]}\n\n";

    private static void sse(HttpExchange exchange, String... chunks) throws IOException {
        exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, 0);
        try (java.io.OutputStream out = exchange.getResponseBody()) {
            for (String chunk : chunks) {
                out.write(chunk.getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        }
    }

    private static void jsonError(HttpExchange exchange, int status, String body, String retryAfter)
            throws IOException {
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        if (retryAfter != null) {
            exchange.getResponseHeaders().add("Retry-After", retryAfter);
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (java.io.OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    /**
     * Consume the request head <i>and</i> its body, so we know the provider really received the whole
     * call.
     *
     * <p>Draining the body is not cosmetic: closing a socket that still has received-but-unread data
     * makes Windows send RST instead of FIN, which would throw away the response bytes we are trying
     * to prove were relayed. That is precisely the flakiness this rewrite removes.</p>
     */
    private static void readRequest(Socket socket) throws IOException {
        InputStream in = socket.getInputStream();
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int read;
        while ((read = in.read()) >= 0) {
            head.write(read);
            int n = head.size();
            byte[] bytes = head.toByteArray();
            if (n >= 4 && bytes[n - 4] == '\r' && bytes[n - 3] == '\n'
                    && bytes[n - 2] == '\r' && bytes[n - 1] == '\n') {
                break;
            }
        }
        int declared = contentLength(head.toString(StandardCharsets.ISO_8859_1));
        assertTrue(declared > 0, "a POST must declare a body, got " + declared);
        // Read exactly the declared body. Reading to EOF would block: the client stays connected
        // waiting for our response.
        in.readNBytes(declared);
    }

    private static int contentLength(String head) {
        for (String line : head.split("\r\n")) {
            int colon = line.indexOf(':');
            if (colon > 0 && line.substring(0, colon).equalsIgnoreCase("Content-Length")) {
                return Integer.parseInt(line.substring(colon + 1).trim());
            }
        }
        return -1;
    }

    /**
     * Promise 1000 bytes, send the head plus one delta, then close gracefully (FIN, not RST).
     *
     * <p>FIN keeps the write ordering guarantee: the bytes already handed to the kernel reach the
     * client before the EOF, so {@code send()} returns a 200 with a body and the reader fails
     * <i>inside</i> the relay loop. RST instead discards those buffered bytes — measured 7 of 8
     * times the client never saw a header at all, which made this test flaky and, worse, put it on
     * the connect-failure branch it is supposed to exclude.</p>
     */
    private static void serveHalfStream(ServerSocket server, AtomicInteger counter) {
        try (Socket socket = server.accept()) {
            counter.incrementAndGet();
            readRequest(socket);
            OutputStream out = socket.getOutputStream();
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n"
                    + "Content-Length: 1000\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.UTF_8));
            out.write(OK_STREAM.getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (IOException ignored) {
            // the truncated stream is the point
        }
    }

    /**
     * Accept the connection, read the request, then RST without answering.
     *
     * <p>Nothing was sent, so the client gets an IOException from {@code send()} — but the request
     * had already reached the provider. This is the shape that used to be mislabelled
     * {@code connect_failed} and retried.</p>
     */
    private static void serveSilentDeath(ServerSocket server, AtomicInteger counter) {
        try (Socket socket = server.accept()) {
            counter.incrementAndGet();
            readRequest(socket);
            socket.getOutputStream().flush();
            socket.setSoLinger(true, 0);
        } catch (IOException ignored) {
            // the abort is the point
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }
}
