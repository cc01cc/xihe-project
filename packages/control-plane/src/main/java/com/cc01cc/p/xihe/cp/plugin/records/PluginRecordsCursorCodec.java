package com.cc01cc.p.xihe.cp.plugin.records;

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
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

@Component
public class PluginRecordsCursorCodec {
    static final int VERSION = 1;
    private static final String KEY_SUFFIX = "-plugin-records-cursor";
    private static final String ALGORITHM = "HmacSHA256";
    private static final int TAG_BYTES = 8;
    private final ObjectMapper objectMapper;
    private final SecretKeySpec key;
    public PluginRecordsCursorCodec(
            @Value("${cp.jwt.secret:xihe-cp-jwt-secret-key-change-in-production}") String secret,
            ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        this.key = new SecretKeySpec(
                (secret + KEY_SUFFIX).getBytes(StandardCharsets.UTF_8), ALGORITHM);
    }
    public record Cursor(int version, String collection, UUID bindingId, String sort, String lastKey,
            String lastId) {
    }
    public String encode(Cursor cursor) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("v", cursor.version());
        payload.put("c", cursor.collection());
        payload.put("b", cursor.bindingId().toString());
        payload.put("s", cursor.sort());
        payload.put("k", cursor.lastKey());
        payload.put("l", cursor.lastId());
        String json;
        try {
            json = objectMapper.writeValueAsString(payload);
        } catch (JacksonException e) {
            throw new CpApiException(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR",
                    "could not serialise the listing cursor", e);
        }
        String encoded = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString(json.getBytes(StandardCharsets.UTF_8));
        return encoded + "." + tag(encoded);
    }
    public Cursor decode(String token) {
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
        String collection = text(payload, "c");
        String binding = text(payload, "b");
        String sort = text(payload, "s");
        String lastId = text(payload, "l");
        if (collection == null || binding == null || sort == null || lastId == null) {
            throw invalid();
        }
        UUID bindingId;
        try {
            bindingId = UUID.fromString(binding);
        } catch (IllegalArgumentException e) {
            throw invalid();
        }
        return new Cursor(versionNode.asInt(-1), collection, bindingId, sort, text(payload, "k"),
                lastId);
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
                    "could not sign the listing cursor", e);
        }
    }
    private static CpApiException invalid() {
        return new CpApiException(HttpStatus.BAD_REQUEST, PluginQueryCompiler.CODE_INVALID_FILTER,
                "cursor is not a listing cursor issued by this binding");
    }
}
