package com.cc01cc.p.xihe.cp.llm;

import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.chat.LlmDispatchBindingAdapter;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderCredentialLease;
import com.cc01cc.p.xihe.cp.provider.ApiInputTypeService;
import com.cc01cc.p.xihe.cp.provider.ProviderConnectionService;
import com.cc01cc.p.xihe.cp.provider.ProviderCredentialAccess;
import com.cc01cc.p.xihe.cp.provider.ProviderCredentialLeaseService;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderCredentialLeaseRepository;
import tools.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * task-1284: the connection-scoped lease identity path at the dispatcher boundary.
 *
 * <p>Plain JUnit + Mockito, no Spring context (same reason as {@code LlmEmbedDispatchTest}: new
 * per-class integration classes would need the context-reuse whitelist, which is outside this
 * card's write_scopes). The three counter-proofs the card names are all here:
 * a run-scoped lease on this path is refused, a lease that {@code redeem} rejects is refused, and
 * the caller cannot supply a key/baseUrl (the carrier is closed).</p>
 */
class LlmLeaseDispatchTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String CHAT_BODY = "{\"model\":\"m\",\"messages\":[],\"stream\":false}";

    private HttpServer provider;

    @AfterEach
    void stopProvider() {
        if (provider != null) {
            provider.stop(0);
        }
    }

    private String startProvider() throws IOException {
        provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicReference<byte[]> seen = new AtomicReference<>();
        provider.createContext("/v1/chat/completions", exchange -> {
            seen.set(exchange.getRequestBody().readAllBytes());
            byte[] body = "{\"id\":\"x\",\"choices\":[]}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        provider.start();
        return "http://127.0.0.1:" + provider.getAddress().getPort() + "/v1";
    }

    private record Harness(LlmDispatcher dispatcher, LlmDispatchRequest request,
                          ProviderCredentialLeaseRepository leaseRepo) {}

    /**
     * @param leaseRunId the lease's run id: {@code null} is the connection-scoped form the judge and
     *     probe use; non-null is the run-scoped form the connection path must refuse.
     * @param redeemThrows when non-null, {@code leases.redeem} throws it (expired/redeemed lease).
     */
    private Harness harness(String baseUrl, String leaseToken, String leaseRunId,
                            RuntimeException redeemThrows, String requestApiTypeId) {
        ProviderConnection connection = new ProviderConnection();
        connection.setId(UUID.randomUUID());
        connection.setOwnerType(ProviderConnection.OWNER_USER);
        connection.setOwnerId(UUID.randomUUID().toString());
        connection.setProviderId("custom-openai-compatible");
        connection.setConnectionKey("k");
        connection.setLabel("fixture");
        connection.setApiTypeId(requestApiTypeId);
        connection.setApiTypeVersion(1);
        connection.setBaseUrl(baseUrl);
        connection.setEnabled(true);
        connection.setStatus(ProviderConnection.STATUS_READY);
        connection.setRevision(5L);
        connection.setCredentialId(UUID.randomUUID());

        ProviderCredentialLease lease = new ProviderCredentialLease();
        lease.setId(UUID.randomUUID());
        lease.setLeaseHash(leaseHash(leaseToken));
        lease.setProviderConnectionId(connection.getId().toString());
        lease.setUserId(UUID.randomUUID().toString());
        lease.setWorkspaceId(UUID.randomUUID().toString());
        lease.setSessionId(UUID.randomUUID().toString());
        lease.setRunId(leaseRunId);
        lease.setProviderId(connection.getProviderId());
        lease.setModel("m");
        lease.setExpiresAt(Instant.now().plusSeconds(30));

        LlmRunSnapshotPort runs = mock(LlmRunSnapshotPort.class);
        ProviderConnectionService connections = mock(ProviderConnectionService.class);
        when(connections.requireUsableForOwner(anyString(), any(), any())).thenReturn(connection);
        ProviderCredentialAccess credentials = mock(ProviderCredentialAccess.class);
        when(credentials.decryptForDelivery(any())).thenReturn("fixture-token");
        ApiInputTypeService apiTypes = mock(ApiInputTypeService.class);
        when(apiTypes.require(anyString(), anyInt())).thenReturn(chatType());
        ProviderCredentialLeaseRepository leaseRepo = mock(ProviderCredentialLeaseRepository.class);
        when(leaseRepo.findByLeaseHash(leaseHash(leaseToken))).thenReturn(Optional.of(lease));
        ProviderCredentialLeaseService leases = mock(ProviderCredentialLeaseService.class);
        if (redeemThrows != null) {
            when(leases.redeem(any())).thenThrow(redeemThrows);
        } else {
            when(leases.redeem(any())).thenReturn(new ProviderCredentialLeaseService.CredentialGrant(
                    "custom-openai-compatible", "openai", "m", baseUrl, "fixture-token", 5L,
                    null, java.util.List.of(), "k", requestApiTypeId, 1, "chat", false, false));
        }
        LlmDispatchRecorder recorder = mock(LlmDispatchRecorder.class);
        LlmDispatchResolver resolver = new LlmDispatchResolver(runs,
                new LlmDispatchBindingAdapter(connections, credentials, leases, leaseRepo, apiTypes), MAPPER,
                new com.cc01cc.p.xihe.cp.egress.OutboundUrlPolicy("127.0.0.1", true));
        LlmDispatcher dispatcher = new LlmDispatcher(resolver, recorder, MAPPER, 10L,
                LlmRetrySettings.disabled(),
                new com.cc01cc.p.xihe.cp.egress.OutboundHttpExecutor());
        byte[] payload = CHAT_BODY.getBytes(StandardCharsets.UTF_8);
        LlmDispatchRequest request = new LlmDispatchRequest(null, requestApiTypeId, 1, null,
                Base64.getEncoder().encodeToString(payload), leaseToken);
        return new Harness(dispatcher, request, leaseRepo);
    }

    private static Map<String, Object> chatType() {
        return Map.of("operation", "chat", "shape", "chat-completions",
                "path", "/chat/completions", "requiredBaseSuffix", "/v1", "authScheme", "bearer");
    }

    @Test
    void connectionScopedLeaseDispatchesThroughCp() throws Exception {
        Harness harness = harness(startProvider(), "pl_token", null, null,
                "openai-chat-completions");
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        LlmDispatchResult result = harness.dispatcher().dispatch(harness.request(), status -> { }, out);

        assertEquals(200, result.httpStatus());
        assertEquals("{\"id\":\"x\",\"choices\":[]}", out.toString(StandardCharsets.UTF_8));
    }

    /** Counter-proof 1: a run-scoped lease must not borrow the connection path. */
    @Test
    void runScopedLeaseIsRefusedOnTheConnectionPath() {
        Harness harness = harness("http://127.0.0.1:1/v1", "pl_token",
                UUID.randomUUID().toString(), null, "openai-chat-completions");
        LlmDispatchException rejected = assertThrows(LlmDispatchException.class, () ->
                harness.dispatcher().dispatch(harness.request(), status -> { },
                        new ByteArrayOutputStream()));
        assertEquals("LEASE_IDENTITY_MISMATCH", rejected.code());
    }

    /** Counter-proof 2: an expired/redeemed lease is refused by the shared redeem gate, named. */
    @Test
    void invalidOrConsumedLeaseIsRefusedWithACode() {
        Harness harness = harness("http://127.0.0.1:1/v1", "pl_token", null,
                new IllegalArgumentException("Provider credential lease is no longer valid"),
                "openai-chat-completions");
        LlmDispatchException rejected = assertThrows(LlmDispatchException.class, () ->
                harness.dispatcher().dispatch(harness.request(), status -> { },
                        new ByteArrayOutputStream()));
        assertEquals("PROVIDER_CREDENTIAL_LEASE_INVALID", rejected.code());
    }

    /** Counter-proof 3: the carrier is closed, so a key/baseUrl in the body has nowhere to land. */
    @Test
    void leaseCarrierHasNoCredentialOrBaseUrlField() {
        java.util.List<String> components = java.util.Arrays.stream(
                        LlmDispatchRequest.class.getRecordComponents())
                .map(java.lang.reflect.RecordComponent::getName)
                .toList();
        assertEquals(java.util.List.of("runId", "apiTypeId", "apiTypeVersion", "connectionRevision",
                "bodyBase64", "lease"), components);
    }

    private static String leaseHash(String token) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
