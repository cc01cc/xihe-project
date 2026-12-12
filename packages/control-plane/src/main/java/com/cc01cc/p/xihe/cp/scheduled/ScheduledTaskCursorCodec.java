package com.cc01cc.p.xihe.cp.scheduled;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

@Component
public class ScheduledTaskCursorCodec {
    static final int VERSION = 1;
    static final String SCOPE_AGGREGATE = "aggregate";
    static final String SCOPE_SESSION = "session";
    private static final String KEY_SUFFIX = "-scheduled-task-cursor";
    private static final String ALGORITHM = "HmacSHA256";
    private static final int TAG_BYTES = 8;
    private static final String CODE_INVALID_CURSOR = "INVALID_CURSOR";
    private static final String DETAIL_INVALID_CURSOR =
            "cursor is not an automation cursor issued by this endpoint";
    private final ObjectMapper objectMapper;
    private final SecretKeySpec key;
    public ScheduledTaskCursorCodec(
            @Value("${cp.jwt.secret:xihe-cp-jwt-secret-key-change-in-production}") String secret,
            ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        this.key = new SecretKeySpec(
                (secret + KEY_SUFFIX).getBytes(StandardCharsets.UTF_8), ALGORITHM);
    }
    public record Position(int version, String scope, String binding, Instant lastCreatedAt,
            UUID lastId) {
    }
    public String encode(Position position) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("v", position.version());
        payload.put("s", position.scope());
        payload.put("b", position.binding());
        payload.put("k", position.lastCreatedAt().toString());
        payload.put("l", position.lastId().toString());
        String json;
        try {
            json = objectMapper.writeValueAsString(payload);
        } catch (JacksonException e) {
            throw new CpApiException(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR",
                    "could not serialise the automation cursor", e);
        }
        String encoded = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString(json.getBytes(StandardCharsets.UTF_8));
        return encoded + "." + tag(encoded);
    }
    public Position decode(String token, String scope, String binding) {
        if (token == null || token.isBlank()) {
            throw invalid();
        }
        int separator = token.lastIndexOf('.');
        if (separator <= 0 || separator == token.length() - 1) {
            throw invalid();
        }
        String encoded = token.substring(0, separator);
        String presentedTag = token.substring(separator + 1);
        if (!MessageDigest.isEqual(tag(encoded).getBytes(StandardCharsets.US_ASCII),
                presentedTag.getBytes(StandardCharsets.US_ASCII))) {
            throw invalid();
        }
        JsonNode payload;
        try {
            payload = objectMapper.readTree(java.util.Base64.getUrlDecoder().decode(encoded));
        } catch (IllegalArgumentException | JacksonException e) {
            throw invalid();
        }
        if (payload == null || !payload.isObject()) {
            throw invalid();
        }
        JsonNode versionNode = payload.path("v");
        if (!versionNode.isNumber()) {
            throw invalid();
        }
        String scopeText = text(payload, "s");
        String bindingText = text(payload, "b");
        String lastCreatedAt = text(payload, "k");
        String lastId = text(payload, "l");
        if (scopeText == null || bindingText == null || lastCreatedAt == null || lastId == null) {
            throw invalid();
        }
        if (!scopeText.equals(scope) || !bindingText.equals(binding)) {
            throw invalid();
        }
        Instant createdAt;
        try {
            createdAt = Instant.parse(lastCreatedAt);
        } catch (DateTimeParseException e) {
            throw invalid();
        }
        UUID id;
        try {
            id = UUID.fromString(lastId);
        } catch (IllegalArgumentException e) {
            throw invalid();
        }
        return new Position(versionNode.asInt(-1), scopeText, bindingText, createdAt, id);
    }
    static int currentVersion() {
        return VERSION;
    }
    private static String text(JsonNode payload, String field) {
        JsonNode value = payload.path(field);
        if (value.isNull() || value.isMissingNode()) {
            return null;
        }
        return value.isTextual() ? value.asText() : null;
    }
    private String tag(String encoded) {
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(key);
            byte[] digest = mac.doFinal(encoded.getBytes(StandardCharsets.UTF_8));
            byte[] truncated = new byte[TAG_BYTES];
            System.arraycopy(digest, 0, truncated, 0, TAG_BYTES);
            return HexFormat.of().formatHex(truncated);
        } catch (GeneralSecurityException e) {
            throw new CpApiException(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR",
                    "could not sign the automation cursor", e);
        }
    }
    private static CpApiException invalid() {
        return new CpApiException(HttpStatus.BAD_REQUEST, CODE_INVALID_CURSOR,
                DETAIL_INVALID_CURSOR);
    }
}
