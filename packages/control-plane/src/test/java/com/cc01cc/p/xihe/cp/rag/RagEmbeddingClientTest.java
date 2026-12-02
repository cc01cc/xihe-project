package com.cc01cc.p.xihe.cp.rag;

import com.cc01cc.p.xihe.cp.llm.LlmDispatchRequest;
import com.cc01cc.p.xihe.cp.llm.LlmDispatchResult;
import com.cc01cc.p.xihe.cp.llm.LlmDispatcher;
import com.cc01cc.p.xihe.cp.llm.LlmUsage;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RagEmbeddingClientTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final LlmDispatcher dispatcher = mock(LlmDispatcher.class);
    private final RagEmbeddingClient client = new RagEmbeddingClient(objectMapper, dispatcher);

    @Test
    void dispatchesThroughCpWithThePinnedEmbeddingBodyAndReturnsVectors() throws Exception {
        when(dispatcher.embed(any(), any(), any())).thenAnswer(invocation -> {
            ((OutputStream) invocation.getArgument(2)).write(
                    ("{\"output\":{\"embeddings\":["
                            + vectorJson() + "," + vectorJson()
                            + "]}}").getBytes(StandardCharsets.UTF_8));
            return new LlmDispatchResult(200, false, 0, 1, LlmUsage.EMPTY);
        });

        List<float[]> vectors = client.embed(profile(), "lease-one", List.of("alpha", "beta"));

        assertEquals(2, vectors.size());
        assertEquals(768, vectors.get(0).length);
        ArgumentCaptor<LlmDispatchRequest> request =
                ArgumentCaptor.forClass(LlmDispatchRequest.class);
        verify(dispatcher).embed(request.capture(), any(), any());
        assertEquals("lease-one", request.getValue().lease());
        assertEquals("dashscope-multimodal-embedding", request.getValue().apiTypeId());
        assertEquals(1, request.getValue().apiTypeVersion());
        assertEquals(3L, request.getValue().connectionRevision());

        JsonNode body = objectMapper.readTree(
                Base64.getDecoder().decode(request.getValue().bodyBase64()));
        assertEquals("tongyi-embedding-vision-flash-2026-03-06",
                body.path("model").asText());
        assertEquals(2, body.path("input").path("contents").size());
        assertEquals(768, body.path("parameters").path("dimension").asInt());
    }

    @Test
    void providerFailureKeepsAStableSafeCodeAndNeverEchoesBody() throws Exception {
        when(dispatcher.embed(any(), any(), any())).thenAnswer(invocation -> {
            ((OutputStream) invocation.getArgument(2)).write(
                    "{\"detail\":\"secret-value\"}".getBytes(StandardCharsets.UTF_8));
            return new LlmDispatchResult(503, false, 0, 1, LlmUsage.EMPTY);
        });

        RagProblem failure = assertThrows(RagProblem.class,
                () -> client.embed(profile(), "lease-one", List.of("alpha")));

        assertEquals(502, failure.getStatus().value());
        assertEquals("EMBEDDING_PROVIDER_UNREACHABLE", failure.getCode());
        assertTrue(!failure.getMessage().contains("secret-value"));
    }

    @Test
    void vectorDimensionMismatchFailsClosed() throws Exception {
        when(dispatcher.embed(any(), any(), any())).thenAnswer(invocation -> {
            ((OutputStream) invocation.getArgument(2)).write(
                    "{\"output\":{\"embeddings\":[{\"type\":\"text\",\"embedding\":[1.0,2.0]}]}}"
                            .getBytes(StandardCharsets.UTF_8));
            return new LlmDispatchResult(200, false, 0, 1, LlmUsage.EMPTY);
        });

        RagProblem failure = assertThrows(RagProblem.class,
                () -> client.embed(profile(), "lease-one", List.of("alpha")));

        assertEquals("EMBEDDING_DIMENSION_MISMATCH", failure.getCode());
    }

    @Test
    void runEmbeddingPassesRunIdentityWithLease() throws Exception {
        when(dispatcher.embed(any(), any(), any())).thenAnswer(invocation -> {
            ((OutputStream) invocation.getArgument(2)).write(
                    ("{\"output\":{\"embeddings\":[" + vectorJson() + "]}}").getBytes(StandardCharsets.UTF_8));
            return new LlmDispatchResult(200, false, 0, 1, LlmUsage.EMPTY);
        });
        String run = UUID.randomUUID().toString();
        client.embedForRun(profile(), "lease-one", List.of("alpha"), run);
        ArgumentCaptor<LlmDispatchRequest> request = ArgumentCaptor.forClass(LlmDispatchRequest.class);
        verify(dispatcher).embed(request.capture(), any(), any());
        assertEquals(run, request.getValue().runId());
        assertEquals("lease-one", request.getValue().lease());
    }

    private static String vectorJson() {
        StringBuilder vector = new StringBuilder("{\"type\":\"text\",\"embedding\":[");
        for (int i = 0; i < 768; i++) {
            if (i > 0) {
                vector.append(',');
            }
            vector.append(i == 0 ? "1.0" : "0.0");
        }
        return vector.append("]}").toString();
    }

    private static RagEmbeddingProfile profile() {
        UUID workspace = UUID.randomUUID();
        UUID user = UUID.randomUUID();
        return new RagEmbeddingProfile(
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
