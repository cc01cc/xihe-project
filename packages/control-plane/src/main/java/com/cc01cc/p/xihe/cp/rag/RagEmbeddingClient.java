package com.cc01cc.p.xihe.cp.rag;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.EmbeddingProfileService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * CP's only Agent RAG dependency: the frozen embed-only endpoint.
 *
 * <p>The Agent never receives workspace ownership, database credentials or
 * document storage responsibilities. CP sends the resolved non-secret profile,
 * one single-use lease, and a bounded text batch; only vectors return.</p>
 */
@Component
public class RagEmbeddingClient {

    static final int MAX_BATCH_TEXTS = 64;
    static final int MAX_BATCH_CHARS = 60_000;
    private static final Pattern SAFE_CODE = Pattern.compile("[A-Z0-9_.-]{1,80}");

    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final String agentBaseUrl;
    private final String agentApiToken;

    @Autowired
    public RagEmbeddingClient(
            ObjectMapper objectMapper,
            @Value("${cp.agent-base-url:http://localhost:12632}") String agentBaseUrl,
            @Value("${cp.agent-api-token:dev-token-not-secure}") String agentApiToken) {
        this(objectMapper, agentBaseUrl, agentApiToken, HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build());
    }

    RagEmbeddingClient(ObjectMapper objectMapper, String agentBaseUrl,
                       String agentApiToken, HttpClient httpClient) {
        this.objectMapper = objectMapper;
        this.agentBaseUrl = agentBaseUrl.replaceAll("/+$", "");
        this.agentApiToken = agentApiToken;
        this.httpClient = httpClient;
    }

    public List<float[]> embed(EmbeddingProfileService.ResolvedProfile profile,
                               String credentialLease, List<String> texts) {
        if (texts == null || texts.isEmpty() || texts.size() > MAX_BATCH_TEXTS) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "Embedding batch must contain 1 to " + MAX_BATCH_TEXTS + " texts");
        }
        long totalChars = texts.stream().mapToLong(text -> text == null ? 0 : text.length()).sum();
        if (totalChars > MAX_BATCH_CHARS) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "Embedding batch is too large");
        }
        String requestId = UUID.randomUUID().toString();
        Map<String, Object> body = new LinkedHashMap<>();
        Map<String, Object> profileView = new LinkedHashMap<>();
        profileView.put("workspaceId", value(profile.workspaceId()));
        profileView.put("userId", value(profile.userId()));
        profileView.put("connectionOwnerType", profile.connectionOwnerType());
        profileView.put("connectionOwnerId", profile.connectionOwnerId());
        profileView.put("connectionOwnerScope", profile.connectionOwnerScope());
        profileView.put("providerId", profile.providerId());
        profileView.put("providerConnectionId", profile.providerConnectionId());
        profileView.put("connectionKey", profile.connectionKey());
        profileView.put("connectionRevision", profile.connectionRevision());
        profileView.put("apiTypeId", profile.apiTypeId());
        profileView.put("apiTypeVersion", profile.apiTypeVersion());
        profileView.put("modelId", profile.modelId());
        profileView.put("dimension", profile.dimension());
        profileView.put("profileScope", profile.profileScope());
        profileView.put("modelSource", profile.modelSource());
        body.put("embeddingProfile", profileView);
        body.put("embeddingCredentialLease", credentialLease);
        body.put("texts", texts);
        try {
            HttpRequest request = HttpRequest.newBuilder(
                            URI.create(agentBaseUrl + "/internal/v1/agent/rag/embed"))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .header("Authorization", "Bearer " + agentApiToken)
                    .header("X-Request-Id", requestId)
                    .timeout(Duration.ofSeconds(60))
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            JsonNode payload = response.body() == null || response.body().isBlank()
                    ? objectMapper.createObjectNode()
                    : objectMapper.readTree(response.body());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw unavailable(requestId, payload.path("code").asText(null));
            }
            if (!"ok".equals(payload.path("status").asText())) {
                throw unavailable(requestId, null);
            }
            if (!profile.modelId().equals(payload.path("model").asText())
                    || profile.dimension() != payload.path("dimension").asInt(-1)) {
                throw unavailable(requestId, "EMBEDDING_DIMENSION_MISMATCH");
            }
            JsonNode vectors = payload.path("vectors");
            if (!vectors.isArray() || vectors.size() != texts.size()) {
                throw unavailable(requestId, null);
            }
            List<float[]> output = new ArrayList<>(vectors.size());
            for (JsonNode row : vectors) {
                if (!row.isArray() || row.size() != profile.dimension()) {
                    throw unavailable(requestId, "EMBEDDING_DIMENSION_MISMATCH");
                }
                float[] vector = new float[row.size()];
                for (int i = 0; i < row.size(); i++) {
                    JsonNode component = row.get(i);
                    if (!component.isNumber()) {
                        throw unavailable(requestId, null);
                    }
                    vector[i] = component.floatValue();
                    if (!Float.isFinite(vector[i])) {
                        throw unavailable(requestId, null);
                    }
                }
                output.add(vector);
            }
            return List.copyOf(output);
        } catch (CpApiException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable(requestId, null);
        } catch (Exception e) {
            throw unavailable(requestId, null);
        }
    }

    private CpApiException unavailable(String requestId, String code) {
        String safe = code != null && SAFE_CODE.matcher(code).matches() && code.startsWith("EMBEDDING_")
                ? code
                : "EMBEDDING_PROVIDER_UNREACHABLE";
        return new CpApiException(HttpStatus.BAD_GATEWAY, safe,
                "Embedding provider request failed", requestId);
    }

    private static String value(UUID id) {
        return id == null ? null : id.toString();
    }
}
