package com.cc01cc.p.xihe.cp.llm;

import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.chat.LlmDispatchBindingAdapter;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderCredentialLeaseRepository;
import com.cc01cc.p.xihe.cp.provider.ApiInputTypeService;
import com.cc01cc.p.xihe.cp.provider.ProviderConnectionService;
import com.cc01cc.p.xihe.cp.provider.ProviderCredentialAccess;
import tools.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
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
 * task-1252: the embedding passthrough at the dispatcher boundary, with a local fake provider.
 *
 * <p>Plain JUnit + Mockito and <b>no Spring context</b>, deliberately: {@code
 * ContextReuseBucketingTest} requires every new per-class integration class to be registered in
 * {@code test/resources/context-reuse/per-class-whitelist.tsv}, which is outside this card's
 * write_scopes. A Spring-free test adds no entry there, so this card cannot repeat the task-1201
 * omission (LlmDispatchHttpTest is still unregistered and keeps that gate red).</p>
 */
class LlmEmbedDispatchTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long CONNECTION_REVISION = 5L;
    private static final String EMBED_BODY =
            "{\"model\":\"text-embedding-3-small\",\"input\":[\"hi\"]}";
    private static final String EMBED_RESPONSE =
            "{\"object\":\"list\",\"model\":\"text-embedding-3-small\","
                    + "\"data\":[{\"object\":\"embedding\",\"index\":0,\"embedding\":[0.1,0.2,0.3]}],"
                    + "\"usage\":{\"prompt_tokens\":7}}";

    private HttpServer provider;
    private final AtomicReference<byte[]> seenBytes = new AtomicReference<>();
    private final AtomicReference<String> seenAuth = new AtomicReference<>();
    private final AtomicReference<String> seenHostPath = new AtomicReference<>();
    private Consumer<HttpExchange> handler;

    @AfterEach
    void stopProvider() {
        if (provider != null) {
            provider.stop(0);
        }
    }

    private String startProvider(int status) throws IOException {
        provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        provider.createContext("/v1/embeddings", exchange -> {
            seenBytes.set(exchange.getRequestBody().readAllBytes());
            seenAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            seenHostPath.set(exchange.getRequestURI().getPath());
            try {
                handler.accept(exchange);
                byte[] body = EMBED_RESPONSE.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            } catch (IOException failure) {
                throw new IllegalStateException(failure);
            }
        });
        provider.start();
        return "http://127.0.0.1:" + provider.getAddress().getPort() + "/v1";
    }

    private record Harness(LlmDispatcher dispatcher, LlmDispatchRecorder recorder,
                           LlmDispatchRequest request) {}

    /**
     * @param connectionApiTypeId the apiType the run's bound connection actually carries; the
     *     request may name a different one, which the dispatcher must reject.
     */
    private Harness harness(String baseUrl, Map<String, Object> definition,
                            String requestApiTypeId, String connectionApiTypeId) {
        LlmRunSnapshot run = runSnapshot(UUID.randomUUID());

        ProviderConnection connection = new ProviderConnection();
        connection.setId(UUID.fromString(run.providerConnectionId()));
        connection.setOwnerType(ProviderConnection.OWNER_USER);
        connection.setOwnerId(run.userId());
        connection.setProviderId("custom-openai-compatible");
        connection.setConnectionKey("k");
        connection.setLabel("fixture");
        connection.setApiTypeId(connectionApiTypeId);
        connection.setApiTypeVersion(1);
        connection.setBaseUrl(baseUrl);
        connection.setEnabled(true);
        connection.setStatus(ProviderConnection.STATUS_READY);
        connection.setRevision(CONNECTION_REVISION);
        connection.setCredentialId(UUID.randomUUID());

        LlmRunSnapshotPort runs = mock(LlmRunSnapshotPort.class);
        when(runs.findById(run.id())).thenReturn(Optional.of(run));
        ProviderConnectionService connections = mock(ProviderConnectionService.class);
        when(connections.requireUsableForOwner(anyString(), any(), any())).thenReturn(connection);
        ProviderCredentialAccess credentials = mock(ProviderCredentialAccess.class);
        when(credentials.decryptForDelivery(any())).thenReturn("fixture-token");
        ProviderCredentialLeaseRepository leaseRepo = mock(ProviderCredentialLeaseRepository.class);
        ApiInputTypeService apiTypes = mock(ApiInputTypeService.class);
        when(apiTypes.require(anyString(), anyInt())).thenReturn(definition);
        LlmDispatchRecorder recorder = mock(LlmDispatchRecorder.class);
        LlmDispatchResolver resolver = new LlmDispatchResolver(runs,
                new LlmDispatchBindingAdapter(connections, credentials, null, leaseRepo, apiTypes), MAPPER,
                new com.cc01cc.p.xihe.cp.egress.OutboundUrlPolicy("127.0.0.1", true));
        LlmDispatcher dispatcher = new LlmDispatcher(resolver, recorder, MAPPER, 10L,
                LlmRetrySettings.disabled(),
                new com.cc01cc.p.xihe.cp.egress.OutboundHttpExecutor());
        byte[] payload = EMBED_BODY.getBytes(StandardCharsets.UTF_8);
        LlmDispatchRequest request = new LlmDispatchRequest(run.id().toString(),
                requestApiTypeId, 1, CONNECTION_REVISION,
                Base64.getEncoder().encodeToString(payload), null);
        return new Harness(dispatcher, recorder, request);
    }

    private static LlmRunSnapshot runSnapshot(UUID runId) {
        return new LlmRunSnapshot(
                runId,
                UUID.randomUUID().toString(),
                UUID.randomUUID().toString(),
                UUID.randomUUID().toString(),
                UUID.randomUUID().toString(),
                CONNECTION_REVISION);
    }

    private static Map<String, Object> embeddingType() {
        return Map.of(
                "operation", "embedding",
                "shape", "openai-embeddings",
                "path", "/embeddings",
                "requiredBaseSuffix", "/v1",
                "authScheme", "bearer");
    }

    private static Map<String, Object> chatType() {
        return Map.of(
                "operation", "chat",
                "shape", "chat-completions",
                "path", "/chat/completions",
                "requiredBaseSuffix", "/v1",
                "authScheme", "bearer");
    }

    @Test
    void embedForwardsExactBytesAndScansPromptTokensAsInputOnly() throws Exception {
        handler = exchange -> { };
        Harness harness = harness(startProvider(200), embeddingType(),
                "openai-embeddings", "openai-embeddings");
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        LlmDispatchResult result = harness.dispatcher().embed(harness.request(), status -> { }, out);

        assertEquals(200, result.httpStatus());
        // body read-only: the provider saw exactly the bytes the caller rendered
        assertEquals(sha256(EMBED_BODY.getBytes(StandardCharsets.UTF_8)), sha256(seenBytes.get()),
                "CP must not re-serialize or inject a field");
        assertEquals("/v1/embeddings", seenHostPath.get());
        assertEquals("Bearer fixture-token", seenAuth.get(),
                "credential header must come from the registry scheme, resolved in CP");
        // the relayed body is byte-identical to the provider's body
        assertEquals(EMBED_RESPONSE, out.toString(StandardCharsets.UTF_8));
        // an embedding call reports only the input side; output stays null rather than 0
        assertEquals(7L, result.usage().inputTokens());
        assertNull(result.usage().outputTokens());

        ArgumentCaptor<byte[]> sent = ArgumentCaptor.forClass(byte[].class);
        ArgumentCaptor<String> outcome = ArgumentCaptor.forClass(String.class);
        verify(harness.recorder(), times(1)).recordAttempt(any(), anyString(), anyInt(), any(),
                sent.capture(), anyInt(), anyBoolean(), anyLong(), anyLong(), any(), anyString(),
                anyInt(), outcome.capture());
        assertEquals(List.of("streamed"), outcome.getAllValues());
        assertEquals(sha256(EMBED_BODY.getBytes(StandardCharsets.UTF_8)), sha256(sent.getAllValues().get(0)));
    }

    @Test
    void dashscopePathDoesNotDuplicateTheConnectionBasePrefix() throws Exception {
        provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        provider.createContext("/api/v1/services/embeddings/multimodal-embedding/multimodal-embedding",
                exchange -> {
                    seenHostPath.set(exchange.getRequestURI().getPath());
                    byte[] body = "{\"output\":{\"embeddings\":[]}}"
                            .getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, body.length);
                    try (OutputStream out = exchange.getResponseBody()) {
                        out.write(body);
                    }
                });
        provider.start();
        String baseUrl = "http://127.0.0.1:" + provider.getAddress().getPort() + "/api/v1";
        Map<String, Object> dashscopeType = Map.of(
                "operation", "embedding",
                "shape", "dashscope-multimodal-embedding",
                "path", "/api/v1/services/embeddings/multimodal-embedding/multimodal-embedding",
                "requiredBaseSuffix", "/api/v1",
                "authScheme", "bearer");
        Harness harness = harness(baseUrl, dashscopeType,
                "dashscope-multimodal-embedding", "dashscope-multimodal-embedding");

        harness.dispatcher().embed(harness.request(), status -> { }, new ByteArrayOutputStream());

        assertEquals("/api/v1/services/embeddings/multimodal-embedding/multimodal-embedding",
                seenHostPath.get());
    }

    @Test
    void embedEndpointRefusesAChatApiType() {
        Harness harness = harness("http://127.0.0.1:1/v1", chatType(),
                "openai-chat-completions", "openai-chat-completions");
        LlmDispatchException rejected = assertThrows(LlmDispatchException.class, () ->
                harness.dispatcher().embed(harness.request(), status -> { }, new ByteArrayOutputStream()));
        assertEquals("API_TYPE_OPERATION_MISMATCH", rejected.code());
    }

    @Test
    void chatDispatchRefusesAnEmbeddingApiType() {
        Harness harness = harness("http://127.0.0.1:1/v1", embeddingType(),
                "openai-embeddings", "openai-embeddings");
        LlmDispatchException rejected = assertThrows(LlmDispatchException.class, () ->
                harness.dispatcher().dispatch(harness.request(), status -> { }, new ByteArrayOutputStream()));
        assertEquals("API_TYPE_OPERATION_MISMATCH", rejected.code());
    }

    @Test
    void embedRefusesAConnectionBoundToADifferentApiType() throws Exception {
        // The run's connection carries the chat type while the request names the embedding type:
        // the binding check must fire before the operation check ever matters.
        handler = exchange -> { };
        Harness harness = harness(startProvider(200), embeddingType(),
                "openai-embeddings", "openai-chat-completions");
        LlmDispatchException rejected = assertThrows(LlmDispatchException.class, () ->
                harness.dispatcher().embed(harness.request(), status -> { }, new ByteArrayOutputStream()));
        assertEquals("API_TYPE_MISMATCH", rejected.code());
    }

    @Test
    void embedRejectsStreamTrueInsteadOfRelayingAPartialBody() throws Exception {
        handler = exchange -> { };
        Harness harness = harness(startProvider(200), embeddingType(),
                "openai-embeddings", "openai-embeddings");
        byte[] streaming = ("{\"model\":\"text-embedding-3-small\",\"input\":[\"hi\"],"
                + "\"stream\":true}").getBytes(StandardCharsets.UTF_8);
        LlmDispatchRequest request = new LlmDispatchRequest(harness.request().runId(),
                "openai-embeddings", 1, CONNECTION_REVISION,
                Base64.getEncoder().encodeToString(streaming), null);

        LlmDispatchException rejected = assertThrows(LlmDispatchException.class, () ->
                harness.dispatcher().embed(request, status -> { }, new ByteArrayOutputStream()));
        assertEquals("LLM_EMBED_STREAM_UNSUPPORTED", rejected.code());
    }

    /**
     * The carrier is a closed record: a caller cannot smuggle a key or a base URL into the dispatch.
     * Jackson binds {@code LlmDispatchRequest} by component names only, so an extra top-level
     * {@code apiKey} / {@code baseUrl} in the JSON body has nowhere to land.
     */
    @Test
    void theRequestCarrierHasNoCredentialOrBaseUrlField() {
        List<String> components = java.util.Arrays.stream(LlmDispatchRequest.class.getRecordComponents())
                .map(java.lang.reflect.RecordComponent::getName)
                .toList();
        assertEquals(List.of("runId", "apiTypeId", "apiTypeVersion", "connectionRevision",
                "bodyBase64", "lease"), components);
        assertTrue(components.stream().noneMatch(name -> name.toLowerCase().contains("key")
                        || name.toLowerCase().contains("url")),
                "CP must not accept a caller-supplied secret or endpoint: " + components);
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
