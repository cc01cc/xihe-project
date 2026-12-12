package com.cc01cc.p.xihe.cp.plugin;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

public final class PluginIndexNaming {
    static final int MAX_IDENTIFIER = 63;
    static final String PREFIX = "pi_";
    private static final int HASH_HEX = 12;
    private static final String SEPARATOR = "_";
    private static final Pattern SEGMENT = Pattern.compile("^[a-z][a-z0-9_]{0,31}$");
    private PluginIndexNaming() {
    }
    public static boolean isSafeSegment(String value) {
        return value != null && SEGMENT.matcher(value).matches();
    }
    public static boolean isDeclarable(PluginIndexDeclaration declaration) {
        if (declaration == null || !isSafeSegment(declaration.collection())
                || !isSafeSegment(declaration.name())) {
            return false;
        }
        List<PluginIndexDeclaration.DeclaredField> fields = declaration.fields();
        if (fields.isEmpty() || fields.size() > 4) {
            return false;
        }
        for (PluginIndexDeclaration.DeclaredField field : fields) {
            if (!isSafeSegment(field.name())) {
                return false;
            }
        }
        return true;
    }
    public static String physicalName(UUID bindingId, String collection, String indexName) {
        if (bindingId == null) {
            throw new IllegalArgumentException("bindingId is required");
        }
        if (!isSafeSegment(collection) || !isSafeSegment(indexName)) {
            throw new IllegalArgumentException("illegal plugin index segment: " + collection + "/"
                    + indexName);
        }
        String digest = sha256Hex(bindingId + "|" + collection + "|" + indexName);
        String suffix = SEPARATOR + digest.substring(0, HASH_HEX);
        int budget = MAX_IDENTIFIER - PREFIX.length() - suffix.length();
        String semantic = collection + SEPARATOR + indexName;
        if (semantic.length() > budget) {
            int collectionBudget = Math.min(collection.length(), Math.max(budget / 2, 1));
            String head = collection.substring(0, collectionBudget);
            int indexBudget = budget - head.length() - SEPARATOR.length();
            String tail = indexName.length() > indexBudget
                    ? indexName.substring(0, Math.max(indexBudget, 1))
                    : indexName;
            semantic = head + SEPARATOR + tail;
            if (semantic.length() > budget) {
                semantic = semantic.substring(0, budget);
            }
        }
        return PREFIX + semantic + suffix;
    }
    private static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(
                    digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }
}
