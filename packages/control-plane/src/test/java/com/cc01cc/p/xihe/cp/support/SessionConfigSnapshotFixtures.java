package com.cc01cc.p.xihe.cp.support;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;

/**
 * task-1520 / V208 fixture: {@code sessions.config_snapshot} is NOT NULL and
 * {@code SessionConfigSnapshotService} is the only production writer. Test code that inserts a
 * {@code Session} straight through a repository bypasses that service, so hundreds of fixtures
 * carried {@code null} and every one of them failed against the real PostgreSQL schema.
 *
 * <p>This class provides the same document <b>shape</b> the service produces
 * ({@code digest}, {@code boundsRevision}, {@code boundsSignature}, {@code bounds},
 * {@code effectiveBounds}, {@code capturedAt}, {@code values}). Tests that assert snapshot
 * <b>semantics</b> (bounds revisions, desired-vs-effective values, child derivation) must still
 * call the real service; this document only stands in for a Session whose configuration is not
 * the subject of the test.</p>
 *
 * <p>Strictly not a production bean: it lives in test sources and no main code references it.</p>
 */
public final class SessionConfigSnapshotFixtures {

    /** Fixed capture time, so re-reading the same row yields the same document. */
    private static final Instant FIXTURE_CAPTURED_AT = Instant.parse("2026-01-01T00:00:00Z");

    private static final String FIXTURE_BOUNDS_REVISION = "fixture";
    private static final String FIXTURE_BOUNDS_SIGNATURE = sha256("fixture-session-bounds");
    private static final String FIXTURE_DIGEST = sha256("fixture-session-config");

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private SessionConfigSnapshotFixtures() {
    }

    /**
     * The minimal document: every root field the service emits, an empty {@code values} object
     * (a fixture Session resolves no declared session-surface key) and an empty {@code bounds}
     * object. {@code SessionConfigSnapshotService.requireFrozen} and {@code deriveForChild}
     * accept this shape, and it is the shape {@code ChatBindingTestSupport} already writes.
     */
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

    /**
     * Any JSON object counts as stored: a {@code null} is the fixture gap this class exists to
     * close. Deliberately not stricter — some fixtures set a bare {@code createObjectNode()}
     * because their Session is never the parent of a derived child, and tightening here would
     * rewrite fixtures whose document is not under test.
     */
    public static boolean isLegal(JsonNode snapshot) {
        return snapshot != null && snapshot.isObject();
    }

    /**
     * JSON literal for a raw {@code INSERT INTO sessions (...)} that must bypass the entity
     * mapping. Produces exactly {@link #minimal()} on the wire.
     */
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
