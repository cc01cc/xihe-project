package com.cc01cc.p.xihe.cp.auth;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * HMAC-signed, run-bound Lease.
 *
 * <p>Wire shape: {@code xhlease.v1.<base64url(payload)>.<base64url(hmac)>}.
 * The payload is canonical JSON with camelCase keys, and the signature covers
 * the exact prefix+payload text. Runtime verifies the same bytes locally; no
 * CP round-trip is needed for signature, audience, expiry or scope.</p>
 */
public final class RunLeaseCodec {

    public static final String PREFIX = "xhlease.v1";
    /** The one business audience honored by both CP and Runtime. */
    public static final String AUDIENCE = "xihe-run-bound";
    public static final Duration MAX_CLOCK_SKEW = Duration.ofSeconds(60);

    public enum Reason {
        MALFORMED,
        BAD_SIGNATURE,
        EXPIRED,
        AUDIENCE_MISMATCH,
        NOT_YET_VALID
    }

    public static final class LeaseRejectedException extends Exception {
        private final Reason reason;

        public LeaseRejectedException(Reason reason, String message) {
            super(message);
            this.reason = reason;
        }

        public Reason reason() {
            return reason;
        }
    }

    public record Claims(
            UUID jti,
            UUID runId,
            UUID sessionId,
            UUID workspaceId,
            String audience,
            long operations,
            Instant issuedAt,
            Instant expiresAt) {

        public boolean allows(long required) {
            return RunLeaseOperations.allows(operations, required);
        }
    }

    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();

    private final byte[] signingKey;
    private final ObjectMapper objectMapper;

    public RunLeaseCodec(String signingKey, ObjectMapper objectMapper) {
        if (signingKey == null || signingKey.isBlank()) {
            throw new IllegalStateException(
                    "cp.runtime-inbound-token is required as the run-lease signing key");
        }
        this.signingKey = signingKey.getBytes(StandardCharsets.UTF_8);
        this.objectMapper = objectMapper;
    }

    public String mint(Claims claims) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("v", 1);
        payload.put("jti", claims.jti().toString());
        payload.put("runId", claims.runId().toString());
        payload.put("sessionId", claims.sessionId().toString());
        payload.put("workspaceId", claims.workspaceId() == null ? null : claims.workspaceId().toString());
        payload.put("aud", claims.audience());
        payload.put("ops", claims.operations());
        payload.put("iat", claims.issuedAt().toString());
        payload.put("exp", claims.expiresAt().toString());
        String encodedPayload;
        try {
            encodedPayload = ENCODER.encodeToString(
                    objectMapper.writeValueAsBytes(payload));
        } catch (Exception error) {
            throw new IllegalStateException("failed to encode run lease payload", error);
        }
        String signingInput = PREFIX + "." + encodedPayload;
        return signingInput + "." + ENCODER.encodeToString(hmac(signingInput));
    }

    public Claims verify(String token, Instant now) throws LeaseRejectedException {
        if (token == null || token.isBlank()) {
            throw new LeaseRejectedException(Reason.MALFORMED, "lease is missing");
        }
        String[] parts = token.split("\\.", -1);
        if (parts.length != 4 || !"xhlease".equals(parts[0]) || !"v1".equals(parts[1])) {
            throw new LeaseRejectedException(Reason.MALFORMED, "lease shape is invalid");
        }
        String signingInput = parts[0] + "." + parts[1] + "." + parts[2];
        byte[] expected = hmac(signingInput);
        byte[] presented;
        try {
            presented = DECODER.decode(parts[3]);
        } catch (IllegalArgumentException error) {
            throw new LeaseRejectedException(Reason.MALFORMED, "lease signature is not base64url");
        }
        if (!MessageDigest.isEqual(expected, presented)) {
            throw new LeaseRejectedException(Reason.BAD_SIGNATURE, "lease signature does not match");
        }
        JsonNode root;
        try {
            root = objectMapper.readTree(DECODER.decode(parts[2]));
        } catch (Exception error) {
            throw new LeaseRejectedException(Reason.MALFORMED, "lease payload is not JSON");
        }
        if (root == null || root.path("v").asInt(-1) != 1) {
            throw new LeaseRejectedException(Reason.MALFORMED, "lease version is unsupported");
        }
        Claims claims = new Claims(
                uuid(root, "jti"),
                uuid(root, "runId"),
                uuid(root, "sessionId"),
                nullableUuid(root, "workspaceId"),
                text(root, "aud"),
                root.path("ops").asLong(-1),
                instant(root, "iat"),
                instant(root, "exp"));
        if (!AUDIENCE.equals(claims.audience())) {
            throw new LeaseRejectedException(Reason.AUDIENCE_MISMATCH,
                    "lease audience is not " + AUDIENCE);
        }
        if (!claims.expiresAt().isAfter(now)) {
            throw new LeaseRejectedException(Reason.EXPIRED, "lease is expired");
        }
        if (claims.issuedAt().isAfter(now.plus(MAX_CLOCK_SKEW))) {
            throw new LeaseRejectedException(Reason.NOT_YET_VALID, "lease is not valid yet");
        }
        if (claims.operations() < 0 || claims.jti() == null || claims.runId() == null
                || claims.sessionId() == null) {
            throw new LeaseRejectedException(Reason.MALFORMED, "lease claims are incomplete");
        }
        return claims;
    }

    public static boolean looksLikeLease(String token) {
        return token != null && token.startsWith(PREFIX + ".");
    }

    private byte[] hmac(String input) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(signingKey, "HmacSHA256"));
            return mac.doFinal(input.getBytes(StandardCharsets.UTF_8));
        } catch (Exception error) {
            throw new IllegalStateException("HmacSHA256 unavailable", error);
        }
    }

    private static UUID uuid(JsonNode root, String field) throws LeaseRejectedException {
        UUID value = nullableUuid(root, field);
        if (value == null) {
            throw new LeaseRejectedException(Reason.MALFORMED, "lease is missing " + field);
        }
        return value;
    }

    private static UUID nullableUuid(JsonNode root, String field) throws LeaseRejectedException {
        JsonNode node = root.path(field);
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        try {
            return UUID.fromString(node.asText());
        } catch (IllegalArgumentException error) {
            throw new LeaseRejectedException(Reason.MALFORMED, "lease " + field + " is not a UUID");
        }
    }

    private static String text(JsonNode root, String field) throws LeaseRejectedException {
        JsonNode node = root.path(field);
        if (!node.isTextual() || node.asText().isBlank()) {
            throw new LeaseRejectedException(Reason.MALFORMED, "lease is missing " + field);
        }
        return node.asText();
    }

    private static Instant instant(JsonNode root, String field) throws LeaseRejectedException {
        try {
            return Instant.parse(text(root, field));
        } catch (java.time.format.DateTimeParseException error) {
            throw new LeaseRejectedException(Reason.MALFORMED, "lease " + field + " is not an instant");
        }
    }
}
