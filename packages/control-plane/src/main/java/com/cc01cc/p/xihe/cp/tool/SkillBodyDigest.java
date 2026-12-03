package com.cc01cc.p.xihe.cp.tool;

import com.fasterxml.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

/** The four body facts durable history may retain for a skill read. */
public record SkillBodyDigest(String contentHash, int sizeBytes, String preview, boolean truncated) {

    public static SkillBodyDigest from(JsonNode result, int previewChars) {
        String text = rawBody(result);
        boolean wireTruncated = result != null && result.isObject()
                && result.path("truncated").asBoolean(false);
        int codePoints = text.codePointCount(0, text.length());
        boolean truncated = wireTruncated || codePoints > previewChars;
        String preview = codePoints <= previewChars
                ? text
                : text.substring(0, text.offsetByCodePoints(0, previewChars));
        return new SkillBodyDigest(sha256Hex(text),
                text.getBytes(StandardCharsets.UTF_8).length, preview, truncated);
    }

    private static String rawBody(JsonNode result) {
        if (result == null || result.isNull()) {
            return "";
        }
        if (result.isTextual()) {
            return result.asText();
        }
        if (result.isObject()) {
            for (String field : List.of("body", "content", "preview", "text")) {
                JsonNode value = result.get(field);
                if (value != null && value.isTextual()) {
                    return value.asText();
                }
            }
        }
        return result.toString();
    }

    private static String sha256Hex(String data) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(data.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }
}
