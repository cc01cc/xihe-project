package com.cc01cc.p.xihe.cp.chat.service;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.policy.SessionConfigWriteGuard;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * task-1541 (DEV-017 第五步): the session configuration snapshot's read/write face.
 *
 * <p>{@code GET} returns the frozen document exactly as {@code sessions.config_snapshot} holds it
 * ({@code values{key:{v,src,clamped,clampedFrom?}}} + {@code digest} + {@code capturedAt}). {@code
 * PATCH} applies the same declaration constraint path as creation and answers a readable 400
 * (key / source layer / allowed range / mode) when a value is out of range.</p>
 *
 * <p>The snapshot is <b>not</b> projected into {@code SessionViews}: the session list view keeps
 * its display-only whitelist, and the snapshot is read only through this endpoint. That is
 * deliberate (card requirement 5) — one write and one read face, no second shape.</p>
 *
 * <p>Authorization is one component ({@link SessionConfigWriteGuard}): read uses the session read
 * guard (owner or invited human), write accepts the owner or a member holding
 * {@code MANAGE_SESSION_CONFIG} in the addressed workspace. No service branches on a role name
 * here.</p>
 */
@RestController
@RequestMapping("/api/v1/sessions/{sessionId}/config")
public class SessionConfigController {

    private final SessionService sessionService;
    private final SessionConfigWriteService writeService;
    private final SessionConfigWriteGuard writeGuard;
    private final ObjectMapper objectMapper;

    public SessionConfigController(SessionService sessionService,
                                   SessionConfigWriteService writeService,
                                   SessionConfigWriteGuard writeGuard,
                                   ObjectMapper objectMapper) {
        this.sessionService = sessionService;
        this.writeService = writeService;
        this.writeGuard = writeGuard;
        this.objectMapper = objectMapper;
    }

    /** The frozen snapshot, never a fresh resolve (DEV-017 §3). */
    @PreAuthorize("isAuthenticated()")
    @GetMapping
    public ResponseEntity<?> getConfig(@PathVariable String sessionId) {
        String userId = TenantContext.getUserId();
        String workspaceId = TenantContext.getWorkspaceId();
        if (userId == null || userId.isBlank()) {
            return ProblemDetailsHandler.workspaceContextRequired();
        }
        try {
            JsonNode snapshot = sessionService.readConfigSnapshot(sessionId, userId, workspaceId);
            return ResponseEntity.ok(asPlainMap(snapshot));
        } catch (CpApiException e) {
            return problem(e);
        }
    }

    /**
     * Applies a subset of keys. The body is {@code {"values": {"<domain>.<key>": <value>}}} — the
     * same shape {@code GET} returns, so a client can round-trip a single entry. Container values
     * may be sent as JSON objects/arrays; the service stores them as text (decision #24).
     */
    @PreAuthorize("isAuthenticated()")
    @PatchMapping
    public ResponseEntity<?> patchConfig(@PathVariable String sessionId,
                                         @RequestHeader(value = "If-Match", required = false) String ifMatch,
                                         @RequestBody(required = false) Map<String, Object> body) {
        String userId = TenantContext.getUserId();
        String workspaceId = TenantContext.getWorkspaceId();
        if (userId == null || userId.isBlank()) {
            return ProblemDetailsHandler.workspaceContextRequired();
        }
        Object rawValues = body == null ? null : body.get("values");
        if (!(rawValues instanceof Map<?, ?> values) || values.isEmpty()) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "values is required and must be a non-empty object");
        }
        Map<String, String> changes = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : values.entrySet()) {
            if (!(entry.getKey() instanceof String key) || key.isBlank()) {
                return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST,
                        "INVALID_REQUEST", "values keys must be non-blank config keys");
            }
            changes.put(key, textOf(entry.getValue()));
        }
        Object rawDigest = body.get("digest");
        if (rawDigest != null && !(rawDigest instanceof String)) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST,
                    "INVALID_REQUEST", "digest must be a string");
        }
        String expectedDigest;
        if (rawDigest instanceof String digest && !digest.isBlank()) {
            expectedDigest = normalizedDigest(digest);
        } else {
            expectedDigest = normalizedDigest(ifMatch);
        }
        if (expectedDigest == null || expectedDigest.isBlank()) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST,
                    "INVALID_REQUEST",
                    "digest or If-Match is required to prevent a lost update");
        }
        try {
            writeGuard.require(userId, workspaceId, sessionId);
        } catch (CpApiException e) {
            return problem(e);
        }
        try {
            JsonNode updated = writeService.apply(sessionId, changes, userId, expectedDigest);
            return ResponseEntity.ok(asPlainMap(updated));
        } catch (CpApiException e) {
            return problem(e);
        }
    }

    /**
     * task-1877: restore inheritance for one key. Deleting the Session desired row and
     * re-rendering is the same write path as PATCH (one guard, one digest check, one
     * re-snapshot); it is not a second surface with its own rule. Idempotent: a key without a
     * desired row still answers the newly rendered document.
     */
    @PreAuthorize("isAuthenticated()")
    @DeleteMapping("/{key}")
    public ResponseEntity<?> resetConfig(@PathVariable String sessionId,
                                         @PathVariable String key,
                                         @RequestHeader(value = "If-Match", required = false) String ifMatch) {
        String userId = TenantContext.getUserId();
        String workspaceId = TenantContext.getWorkspaceId();
        if (userId == null || userId.isBlank()) {
            return ProblemDetailsHandler.workspaceContextRequired();
        }
        String expectedDigest = normalizedDigest(ifMatch);
        if (expectedDigest == null || expectedDigest.isBlank()) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "If-Match is required to prevent a lost update");
        }
        try {
            writeGuard.require(userId, workspaceId, sessionId);
        } catch (CpApiException e) {
            return problem(e);
        }
        try {
            JsonNode updated = writeService.reset(sessionId, key, userId, expectedDigest);
            return ResponseEntity.ok(asPlainMap(updated));
        } catch (CpApiException e) {
            return problem(e);
        }
    }

    /**
     * The snapshot is built and stored with Jackson 2 ({@code SessionConfigSnapshotService}), but the
     * Boot 4 MVC converter is Jackson 3, which serializes an unknown Jackson 2 {@code JsonNode} as a
     * POJO — the wire body then carries {@code nodeType}/{@code object}/{@code textual} and none of
     * {@code values}/{@code digest}/{@code capturedAt} (measured on a real stack, task-1541). The
     * snapshot therefore leaves this class as a plain map, the same boundary conversion
     * {@code WorkspaceProbeSupport#probeDirectAttachSnapshot} uses. A non-object document is data
     * damage, not an empty configuration: it is named rather than answered as {@code {}}.
     */
    private Map<String, Object> asPlainMap(JsonNode node) {
        if (node == null || !node.isObject()) {
            throw new CpApiException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "SESSION_CONFIG_SNAPSHOT_UNREADABLE",
                    "This session's configuration snapshot is not a JSON object document");
        }
        return objectMapper.convertValue(node, new TypeReference<Map<String, Object>>() { });
    }

    /** Scalars go through as text; containers are serialized so the declaration parser sees JSON. */
    private String textOf(Object value) {
        if (value == null) {
            return "";
        }
        if (value instanceof Map<?, ?> || value instanceof Iterable<?>) {
            return objectMapper.valueToTree(value).toString();
        }
        return String.valueOf(value);
    }

    private static ResponseEntity<Map<String, Object>> problem(CpApiException e) {
        return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
    }

    /**
     * task-1859: accepts the body digest or the standard If-Match header (quoted ETag form is
     * normalized). A missing precondition is a 400 rather than an implicit last-write-wins.
     */
    private static String normalizedDigest(String raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim();
        if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }
}
