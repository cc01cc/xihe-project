package com.cc01cc.p.xihe.cp.rag;

import com.cc01cc.p.xihe.cp.llm.LlmDispatchException;
import com.cc01cc.p.xihe.cp.llm.LlmDispatchRequest;
import com.cc01cc.p.xihe.cp.llm.LlmDispatchResult;
import com.cc01cc.p.xihe.cp.llm.LlmDispatcher;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * CP-owned embedding dispatch for RAG.
 *
 * <p>task-1736: the Agent no longer redeems a provider lease and calls the
 * provider itself. CP builds the pinned DashScope request, dispatches it through
 * the existing {@link LlmDispatcher}, and returns only validated vectors to the
 * RAG transaction. The provider key never leaves CP.</p>
 */
@Component
public class RagEmbeddingClient implements RagEmbeddingPort {

    private static final Logger logger = LoggerFactory.getLogger(RagEmbeddingClient.class);
    private static final Pattern SAFE_CODE = Pattern.compile("[A-Z0-9_.-]{1,80}");

    private final ObjectMapper objectMapper;
    private final LlmDispatcher dispatcher;

    public RagEmbeddingClient(ObjectMapper objectMapper, LlmDispatcher dispatcher) {
        this.objectMapper = objectMapper;
        this.dispatcher = dispatcher;
    }

    @Override
    public List<float[]> embed(RagEmbeddingProfile profile,
                               String credentialLease, List<String> texts) {
        return dispatch(profile, credentialLease, texts, null);
    }

    @Override
    public List<float[]> embedForRun(RagEmbeddingProfile profile, String credentialLease,
                                     List<String> texts, String runId) {
        if (runId == null || runId.isBlank()) {
            throw unavailable("EMBEDDING_PROVIDER_UNREACHABLE");
        }
        return dispatch(profile, credentialLease, texts, runId);
    }

    private List<float[]> dispatch(RagEmbeddingProfile profile,
                                   String credentialLease, List<String> texts, String runId) {
        if (texts == null || texts.isEmpty() || texts.size() > MAX_BATCH_TEXTS) {
            throw new RagProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "Embedding batch must contain 1 to " + MAX_BATCH_TEXTS + " texts");
        }
        long totalChars = texts.stream().mapToLong(text -> text == null ? 0 : text.length()).sum();
        if (totalChars > MAX_BATCH_CHARS) {
            throw new RagProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "Embedding batch is too large");
        }
        if (credentialLease == null || credentialLease.isBlank()) {
            throw unavailable("EMBEDDING_PROVIDER_UNREACHABLE");
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", profile.modelId());
        body.put("input", Map.of("contents", texts.stream()
                .map(text -> Map.of("text", text == null ? "" : text))
                .toList()));
        body.put("parameters", Map.of("dimension", profile.dimension()));

        try {
            byte[] payload = objectMapper.writeValueAsBytes(body);
            LlmDispatchRequest request = new LlmDispatchRequest(
                    runId,
                    profile.apiTypeId(),
                    profile.apiTypeVersion(),
                    profile.connectionRevision(),
                    Base64.getEncoder().encodeToString(payload),
                    credentialLease);
            ByteArrayOutputStream response = new ByteArrayOutputStream();
            LlmDispatchResult result = dispatcher.embed(request, status -> { }, response);
            if (result.httpStatus() == 401 || result.httpStatus() == 403) {
                logger.warn("embedding dispatch rejected status={} apiType={}",
                        result.httpStatus(), profile.apiTypeId());
                throw unavailable("EMBEDDING_PROVIDER_AUTH_FAILED");
            }
            if (result.httpStatus() < 200 || result.httpStatus() >= 300) {
                logger.warn("embedding dispatch failed status={} apiType={}",
                        result.httpStatus(), profile.apiTypeId());
                throw unavailable("EMBEDDING_PROVIDER_UNREACHABLE");
            }
            JsonNode payloadNode = objectMapper.readTree(response.toByteArray());
            return parseVectors(payloadNode.path("output").path("embeddings"),
                    texts.size(), profile.dimension());
        } catch (RagProblem failure) {
            throw failure;
        } catch (LlmDispatchException rejected) {
            // Dispatch rejection text can carry provider/contract details; expose
            // only the stable embedding category, never the underlying detail.
            logger.warn("embedding dispatch contract rejected code={} apiType={}",
                    rejected.code(), profile.apiTypeId());
            throw unavailable("EMBEDDING_PROVIDER_UNREACHABLE");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            logger.warn("embedding dispatch interrupted apiType={}", profile.apiTypeId());
            throw unavailable("EMBEDDING_PROVIDER_UNREACHABLE");
        } catch (Exception failure) {
            logger.warn("embedding dispatch failed apiType={} exception={}",
                    profile.apiTypeId(), failure.getClass().getSimpleName());
            throw unavailable("EMBEDDING_PROVIDER_UNREACHABLE");
        }
    }

    private List<float[]> parseVectors(JsonNode embeddings, int expected, int dimension) {
        if (!embeddings.isArray() || embeddings.size() != expected) {
            throw unavailable("EMBEDDING_RESPONSE_INVALID");
        }
        List<float[]> output = new ArrayList<>(embeddings.size());
        for (JsonNode item : embeddings) {
            if (!"text".equals(item.path("type").asText())) {
                throw unavailable("EMBEDDING_RESPONSE_INVALID");
            }
            JsonNode row = item.path("embedding");
            if (!row.isArray() || row.size() != dimension) {
                throw unavailable("EMBEDDING_DIMENSION_MISMATCH");
            }
            float[] vector = new float[row.size()];
            for (int i = 0; i < row.size(); i++) {
                JsonNode component = row.get(i);
                if (!component.isNumber()) {
                    throw unavailable("EMBEDDING_RESPONSE_INVALID");
                }
                vector[i] = component.floatValue();
                if (!Float.isFinite(vector[i])) {
                    throw unavailable("EMBEDDING_RESPONSE_INVALID");
                }
            }
            output.add(vector);
        }
        return List.copyOf(output);
    }

    private static RagProblem unavailable(String code) {
        String safe = code != null && SAFE_CODE.matcher(code).matches() && code.startsWith("EMBEDDING_")
                ? code
                : "EMBEDDING_PROVIDER_UNREACHABLE";
        return new RagProblem(HttpStatus.BAD_GATEWAY, safe,
                "Embedding provider request failed");
    }
}
