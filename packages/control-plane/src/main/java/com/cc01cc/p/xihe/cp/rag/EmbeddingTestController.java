package com.cc01cc.p.xihe.cp.rag;

import com.cc01cc.p.xihe.cp.error.ProblemException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * PLAN-0485 T2.3: embedding test action. The public body must stay empty —
 * owner/profile/credential/model values come only from the authenticated
 * request context and the saved effective profile.
 */
@RestController
@RequestMapping("/api/v1/config/embedding")
public class EmbeddingTestController {

    private final RagRequestContextPort context;
    private final RagWorkspaceAccessPort workspaces;
    private final RagEmbeddingProfilePort ragProfiles;
    private final RagEmbeddingCredentialPort credentials;
    private final RagEmbeddingPort embeddings;

    public EmbeddingTestController(
            RagRequestContextPort context,
            RagWorkspaceAccessPort workspaces,
            RagEmbeddingProfilePort ragProfiles,
            RagEmbeddingCredentialPort credentials,
            RagEmbeddingPort embeddings) {
        this.context = context;
        this.workspaces = workspaces;
        this.ragProfiles = ragProfiles;
        this.credentials = credentials;
        this.embeddings = embeddings;
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/effective")
    public ResponseEntity<Map<String, Object>> effective(
            @RequestHeader(value = "X-Workspace-Id", required = false) String headerWorkspaceId,
            @RequestParam(value = "workspaceId", required = false) String queryWorkspaceId) {
        String userIdValue = context.userId();
        if (userIdValue == null || userIdValue.isBlank()) {
            throw new RagProblem(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED",
                    "Authentication is required");
        }
        UUID userId = UUID.fromString(userIdValue);
        context.requireWorkspaceMatches(headerWorkspaceId);
        context.requireWorkspaceMatches(queryWorkspaceId);
        String wsValue = headerWorkspaceId != null && !headerWorkspaceId.isBlank()
                ? headerWorkspaceId
                : queryWorkspaceId != null && !queryWorkspaceId.isBlank()
                        ? queryWorkspaceId
                        : context.workspaceId();
        requireWorkspaceAccess(wsValue, userIdValue);
        UUID workspaceId = wsValue == null || wsValue.isBlank() ? null : UUID.fromString(wsValue);

        Map<String, Object> response = new LinkedHashMap<>();
        Map<String, Object> contract = new LinkedHashMap<>();
        contract.put("modelId", ragProfiles.fixedModel());
        contract.put("dimension", ragProfiles.fixedDimension());
            response.put("contract", contract);
        RagEmbeddingProfilePort.EffectiveProfile effective = ragProfiles.effective(userId, workspaceId);
        if (effective == null) {
            response.put("profile", null);
            response.put("profileScope", null);
            response.put("resolved", null);
            return ResponseEntity.ok(response);
        }
        Map<String, Object> unit = new LinkedHashMap<>();
        unit.put("providerId", effective.providerId());
        unit.put("connectionKey", effective.connectionKey());
        unit.put("model", effective.model());
        response.put("profile", unit);
        response.put("profileScope", effective.profileScope());
        try {
            response.put("resolved", ragProfiles.describe(userId, workspaceId));
        } catch (ProblemException conflict) {
            response.put("resolved", null);
            response.put("code", conflict.getCode());
        }
        return ResponseEntity.ok(response);
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/test")
    public ResponseEntity<Map<String, Object>> test(
            @RequestBody(required = false) Map<String, Object> body,
            @RequestHeader(value = "X-Workspace-Id", required = false) String headerWorkspaceId) {
        if (body != null && !body.isEmpty()) {
            throw new RagProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "Embedding test takes no request body");
        }
        String userIdValue = context.userId();
        if (userIdValue == null || userIdValue.isBlank()) {
            throw new RagProblem(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED",
                    "Authentication is required");
        }
        UUID userId = UUID.fromString(userIdValue);
        context.requireWorkspaceMatches(headerWorkspaceId);
        String wsValue = headerWorkspaceId != null && !headerWorkspaceId.isBlank()
                ? headerWorkspaceId
                : context.workspaceId();
        requireWorkspaceAccess(wsValue, userIdValue);
        UUID workspaceId = wsValue == null || wsValue.isBlank() ? null : UUID.fromString(wsValue);

        UUID workspace = workspaceId;
        RagEmbeddingProfile profile = ragProfiles.resolveForRag(userId, workspace);
        String requestId = UUID.randomUUID().toString();
        String lease = credentials.issueRagLease(profile, userIdValue,
                workspace == null ? null : workspace.toString(), null, null);

        try {
            embeddings.embed(profile, lease, List.of("xihe embedding test"));
            Map<String, Object> safe = new LinkedHashMap<>();
            safe.put("status", "ok");
            safe.put("model", profile.modelId());
            safe.put("dimension", profile.dimension());
            safe.put("requestId", requestId);
            return ResponseEntity.ok(safe);
        } catch (RagProblem e) {
            throw e;
        } catch (Exception e) {
            throw new RagProblem(HttpStatus.BAD_GATEWAY, "EMBEDDING_PROVIDER_UNREACHABLE",
                    "Embedding provider is unreachable", e);
        }
    }

    private void requireWorkspaceAccess(String wsValue, String userIdValue) {
        if (wsValue != null && !wsValue.isBlank()) {
            workspaces.requireAccessible(wsValue, userIdValue);
        }
    }
}
