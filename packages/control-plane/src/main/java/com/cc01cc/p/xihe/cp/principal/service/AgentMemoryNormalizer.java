package com.cc01cc.p.xihe.cp.principal.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.HexFormat;
import java.util.regex.Pattern;

public final class AgentMemoryNormalizer {
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final Pattern ZERO_WIDTH = Pattern.compile("[\\u200B-\\u200D\\uFEFF]");
    private static final HexFormat HEX = HexFormat.of();
    private AgentMemoryNormalizer() {}
    public static String normalize(String content) {
        if (content == null) {
            return "";
        }
        String composed = Normalizer.normalize(content, Normalizer.Form.NFC);
        String collapsed = collapse(composed.strip());
        String withoutInvisible = ZERO_WIDTH.matcher(collapsed).replaceAll("");
        return collapse(withoutInvisible);
    }
    public static String sha256Hex(String normalized) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HEX.formatHex(digest.digest(normalized.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable in this JVM", e);
        }
    }
    private static String collapse(String value) {
        return WHITESPACE.matcher(value).replaceAll(" ").strip();
    }
}
