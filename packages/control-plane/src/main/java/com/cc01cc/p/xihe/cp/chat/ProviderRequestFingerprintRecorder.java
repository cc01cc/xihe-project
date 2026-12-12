package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.chat.entity.ChatRunProviderRequest;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunProviderRequestRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;

@Component
public class ProviderRequestFingerprintRecorder {
    public static final String EVENT_NAME = "provider_request_fingerprint";
    private static final Logger LOGGER = LoggerFactory.getLogger(ProviderRequestFingerprintRecorder.class);
    private static final String TIER_FULL = ChatRunProviderRequest.TIER_FULL;
    private static final String TIER_METADATA = ChatRunProviderRequest.TIER_METADATA;
    private static final String TIER_OFF = ChatRunProviderRequest.TIER_OFF;
    private final ChatRunProviderRequestRepository providerRequestRepository;
    private final ObjectMapper objectMapper;
    public ProviderRequestFingerprintRecorder(ChatRunProviderRequestRepository providerRequestRepository,
                                              ObjectMapper objectMapper) {
        this.providerRequestRepository = providerRequestRepository;
        this.objectMapper = objectMapper;
    }
    @Transactional
    public void recordFirstDispatch(Map<?, ?> payload, String runId) {
        try {
            UUID runUuid = UUID.fromString(runId);
            JsonNode documentNode = documentNode(payload);
            int providerStep = documentNode.path("providerStep").asInt(ChatRunProviderRequest.V1_PROVIDER_STEP);
            if (providerStep < 1) {
                throw new IllegalArgumentException("Invalid provider step " + providerStep);
            }
            Object rawRequest = payload.get("request");
            Map<?, ?> request = rawRequest instanceof Map<?, ?> map ? map : Map.of();
            Map<?, ?> audit = payload.get("audit") instanceof Map<?, ?> map ? map : Map.of();
            String tier = tierOf(audit);
            CapturedBytes requestBody = capturedBytes(audit.get("request"), tier);
            CapturedBytes responseBody = capturedBytes(audit.get("response"), tier);
            CapturedBytes errorBody = capturedBytes(audit.get("errorBody"), tier);
            int inserted = providerRequestRepository.insertStep(
                    runUuid,
                    providerStep,
                    documentNode.path("dispatchAttempt").asInt(ChatRunProviderRequest.V1_DISPATCH_ATTEMPT),
                    requiredString(request, "apiTypeId"),
                    optionalInt(request, "apiTypeVersion"),
                    requiredString(request, "model"),
                    requiredInt(request, "messageCount"),
                    requiredInt(request, "toolCount"),
                    requiredLong(request, "bytesTotal"),
                    jsonOf(request, "roleHistogram", "{}"),
                    jsonOf(request, "systemSources", "{}"),
                    documentNode.toString(),
                    Instant.now(),
                    tier,
                    optionalInt(audit, "httpStatus"),
                    optionalBoolean(audit, "streamed"),
                    optionalString(audit, "finishReason"),
                    optionalInt(audit, "ttftMs"),
                    optionalInt(audit, "totalMs"),
                    requestBody.sha256(),
                    requestBody.bytes(),
                    requestBody.body(),
                    responseBody.sha256(),
                    responseBody.bytes(),
                    responseBody.body(),
                    errorBody.sha256(),
                    errorBody.bytes(),
                    errorBody.body(),
                    optionalLong(audit, "cacheRead"),
                    optionalLong(audit, "cacheWrite"),
                    jsonOf(audit, "requestParams", null),
                    jsonOf(audit, "toolSurface", null),
                    audit.isEmpty() ? "{}" : objectMapper.valueToTree(audit).toString());
            if (inserted == 0) {
                LOGGER.debug("[LIFECYCLE] service=cp event=provider_fingerprint_write_skipped runId={}"
                        + " step={} document=already_recorded", runId, providerStep);
            }
        } catch (RuntimeException exception) {
            LOGGER.warn("[LIFECYCLE] service=cp event=provider_fingerprint_dropped runId={} reason={}",
                    runId, exception.getMessage());
        }
    }
    private JsonNode documentNode(Map<?, ?> payload) {
        Object rawDocument = payload.get("document");
        if (!(rawDocument instanceof Map<?, ?> document)) {
            throw new IllegalArgumentException("Missing provider fingerprint document");
        }
        JsonNode documentNode = objectMapper.valueToTree(document);
        if (documentNode.hasNonNull("algo")) {
            if (!"sha256".equals(documentNode.path("algo").asText(""))) {
                throw new IllegalArgumentException(
                        "Unsupported provider fingerprint algo: " + documentNode.path("algo").asText(""));
            }
        } else if (!documentNode.hasNonNull("status")) {
            throw new IllegalArgumentException("Provider fingerprint document has no algo/status");
        }
        return documentNode;
    }
    private static String tierOf(Map<?, ?> audit) {
        Object value = audit.get("tier");
        if (!(value instanceof String tier)) {
            return TIER_METADATA;
        }
        return switch (tier) {
            case TIER_FULL -> TIER_FULL;
            case TIER_OFF -> TIER_OFF;
            default -> TIER_METADATA;
        };
    }
    private CapturedBytes capturedBytes(Object rawBlock, String tier) {
        if (!(rawBlock instanceof Map<?, ?> block) || TIER_OFF.equals(tier)) {
            return CapturedBytes.NONE;
        }
        String declaredSha = optionalString(block, "sha256");
        Long declaredBytes = optionalLong(block, "bytes");
        Object rawBody = block.get("bodyB64");
        if (!TIER_FULL.equals(tier) || !(rawBody instanceof String encoded)) {
            return new CapturedBytes(declaredSha, declaredBytes, null);
        }
        byte[] body;
        try {
            body = Base64.getDecoder().decode(encoded);
        } catch (IllegalArgumentException exception) {
            return new CapturedBytes(null, declaredBytes, null);
        }
        String sha = sha256(body);
        if (declaredSha != null && !declaredSha.equalsIgnoreCase(sha)) {
            LOGGER.warn("[LIFECYCLE] service=cp event=provider_audit_sha_mismatch declared={} actual={}",
                    declaredSha, sha);
        }
        return new CapturedBytes(sha, (long) body.length, body);
    }
    private static String sha256(byte[] body) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 unavailable", exception);
        }
    }
    private record CapturedBytes(String sha256, Long bytes, byte[] body) {
        static final CapturedBytes NONE = new CapturedBytes(null, null, null);
    }
    private static String requiredString(Map<?, ?> payload, String key) {
        Object value = payload.get(key);
        if (!(value instanceof String string) || string.isBlank()) {
            throw new IllegalArgumentException("Missing provider fingerprint field " + key);
        }
        return string;
    }
    private static String optionalString(Map<?, ?> payload, String key) {
        Object value = payload.get(key);
        return value instanceof String string && !string.isBlank() ? string : null;
    }
    private static Integer optionalInt(Map<?, ?> payload, String key) {
        Object value = payload.get(key);
        return value instanceof Number number ? number.intValue() : null;
    }
    private static Long optionalLong(Map<?, ?> payload, String key) {
        Object value = payload.get(key);
        return value instanceof Number number ? number.longValue() : null;
    }
    private static Boolean optionalBoolean(Map<?, ?> payload, String key) {
        Object value = payload.get(key);
        return value instanceof Boolean bool ? bool : null;
    }
    private static int requiredInt(Map<?, ?> payload, String key) {
        Object value = payload.get(key);
        if (!(value instanceof Number number)) {
            throw new IllegalArgumentException("Missing provider fingerprint field " + key);
        }
        return number.intValue();
    }
    private static long requiredLong(Map<?, ?> payload, String key) {
        Object value = payload.get(key);
        if (!(value instanceof Number number)) {
            throw new IllegalArgumentException("Missing provider fingerprint field " + key);
        }
        return number.longValue();
    }
    private String jsonOf(Map<?, ?> payload, String key, String fallback) {
        Object value = payload.get(key);
        if (!(value instanceof Map<?, ?> map) || map.isEmpty()) {
            return fallback;
        }
        return objectMapper.valueToTree(map).toString();
    }
}
