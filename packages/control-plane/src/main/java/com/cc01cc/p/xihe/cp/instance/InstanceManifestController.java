package com.cc01cc.p.xihe.cp.instance;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;
import java.util.Set;

/**
 * The read/write face of the instance manifest: {@code GET/PATCH /api/v1/instance/manifest}.
 *
 * <p>The endpoint is instance-scoped: the actor must already be authenticated; read requires
 * {@code READ_INSTANCE_CONTENT}, write requires {@code WRITE_INSTANCE_CONTENT}. The request
 * body never carries an instance id, so a tab cannot redirect the edit at another instance.</p>
 */
@RestController
public class InstanceManifestController {

    private final InstanceManifestService service;
    private final RequesterAuthority authority;
    private final ObjectMapper objectMapper;

    public InstanceManifestController(InstanceManifestService service, RequesterAuthority authority,
                                      ObjectMapper objectMapper) {
        this.service = service;
        this.authority = authority;
        this.objectMapper = objectMapper;
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/api/v1/instance/manifest")
    public ResponseEntity<?> read() {
        if (!authority.holdsActionAtom("READ_INSTANCE_CONTENT")) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "Instance manifest is not readable by this user");
        }
        try {
            InstanceManifestWire.View view = service.read();
            return ResponseEntity.ok()
                    .eTag(etag(view))
                    .body(view);
        } catch (CpApiException error) {
            return ProblemDetailsHandler.problemResponse(
                    error.getStatus(), error.getCode(), error.getMessage());
        }
    }

    @PreAuthorize("isAuthenticated()")
    @PatchMapping("/api/v1/instance/manifest")
    public ResponseEntity<?> patch(
            @RequestBody String body,
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @RequestParam(value = "reason", required = false) String reason) {
        if (!authority.holdsActionAtom("WRITE_INSTANCE_CONTENT")) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "Instance manifest is not writable by this user");
        }
        UUID actor = currentUserId();
        if (actor == null) {
            return ProblemDetailsHandler.missingPrincipal("User context is required");
        }
        try {
            InstanceManifestWire.Patch patch = parsePatch(body);
            InstanceManifestWire.View view = service.write(actor.toString(), patch, reason, ifMatch);
            return ResponseEntity.ok()
                    .eTag(etag(view))
                    .body(view);
        } catch (CpApiException error) {
            return ProblemDetailsHandler.problemResponse(
                    error.getStatus(), error.getCode(), error.getMessage());
        }
    }

    private InstanceManifestWire.Patch parsePatch(String raw) {
        JsonNode root;
        try {
            root = objectMapper.readTree(raw);
        } catch (tools.jackson.core.JacksonException error) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "Manifest patch is not valid JSON");
        }
        if (root == null || !root.isObject()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "Manifest patch must be a JSON object");
        }
        Set<String> allowed = Set.of("expectedRevision", "expectedSha256", "description", "purpose",
                "storageRoots", "removeStorageRootIds", "labels", "notes",
                "removeLabelKeys", "removeNoteIds");
        Set<String> unknown = new java.util.LinkedHashSet<>();
        root.properties().forEach(entry -> {
            if (!allowed.contains(entry.getKey())) {
                unknown.add(entry.getKey());
            }
        });
        if (!unknown.isEmpty()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "Unknown manifest field: " + String.join(",", unknown));
        }
        return objectMapper.treeToValue(root, InstanceManifestWire.Patch.class);
    }

    private static String etag(InstanceManifestWire.View view) {
        return '"' + view.sha256() + '"';
    }

    private static UUID currentUserId() {
        String raw = TenantContext.getUserId();
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException error) {
            return null;
        }
    }
}
