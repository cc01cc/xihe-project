package com.cc01cc.p.xihe.cp.support;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;

public final class SessionConfigSnapshotFixtures {
    private static final Instant FIXTURE_CAPTURED_AT = Instant.parse("2026-01-01T00:00:00Z");
    private static final String FIXTURE_BOUNDS_REVISION = "fixture";
    private static final String FIXTURE_BOUNDS_SIGNATURE = sha256("fixture-session-bounds");
    private static final String FIXTURE_DIGEST = sha256("fixture-session-config");
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;
    private SessionConfigSnapshotFixtures() {
    }
    public static ObjectNode minimal() {
        ObjectNode root = NODES.objectNode();
        root.put("digest", FIXTURE_DIGEST);
        root.put("boundsRevision", FIXTURE_BOUNDS_REVISION);
        root.put("boundsSignature", FIXTURE_BOUNDS_SIGNATURE);
        root.set("bounds", NODES.objectNode());
        root.set("effectiveBounds", NODES.objectNode());
        root.put("capturedAt", FIXTURE_CAPTURED_AT.toString());
        root.set("values", NODES.objectNode());
        return root;
    }
    public static boolean isLegal(JsonNode snapshot) {
        return snapshot != null && snapshot.isObject();
    }
    public static String minimalJsonLiteral() {
        return "{"
                + "\"digest\":\"" + FIXTURE_DIGEST + "\","
                + "\"boundsRevision\":\"" + FIXTURE_BOUNDS_REVISION + "\","
                + "\"boundsSignature\":\"" + FIXTURE_BOUNDS_SIGNATURE + "\","
                + "\"bounds\":{},"
                + "\"effectiveBounds\":{},"
                + "\"capturedAt\":\"" + FIXTURE_CAPTURED_AT + "\","
                + "\"values\":{}"
                + "}";
    }
    private static String sha256(String value) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(sha.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 is unavailable", unavailable);
        }
    }
}
