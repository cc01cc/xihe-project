package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.chat.ChatRunStatusReadService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.service.SessionReadService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

@Service
public class TieredQueryService {
    private static final String TOOL_SESSION_CONTENT = "session_content_read";
    private final SessionReadService sessionReadService;
    private final ChatRunStatusReadService chatRunStatusReadService;
    private final GrantAuthorizationService grantAuthorizationService;
    public TieredQueryService(SessionReadService sessionReadService,
                              ChatRunStatusReadService chatRunStatusReadService,
                              GrantAuthorizationService grantAuthorizationService) {
        this.sessionReadService = sessionReadService;
        this.chatRunStatusReadService = chatRunStatusReadService;
        this.grantAuthorizationService = grantAuthorizationService;
    }
    public record Tier1Status(String sessionId, String runId, String state, Instant at) {}
    public record Tier2Access(boolean allowed) {}
    public Tier1Status tier1Status(String requesterSessionId, String targetSessionId) {
        SessionReadService.SessionPathView requester = requireSession(requesterSessionId, "requesterSessionId");
        SessionReadService.SessionPathView target = requireSession(targetSessionId, "targetSessionId");
        requireDownwardChain(requester, target);
        ChatRunStatusReadService.ChatRunStatusView run = chatRunStatusReadService
                .findLatestBySession(target.id().toString())
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, "NOT_FOUND",
                        "Target session has no run"));
        Instant at = run.updatedAt() != null ? run.updatedAt() : run.createdAt();
        return new Tier1Status(target.id().toString(), run.id().toString(), run.status(), at);
    }
    public Tier2Access tier2Access(String requesterSessionId, String targetSessionId) {
        SessionReadService.SessionPathView requester = requireSession(requesterSessionId, "requesterSessionId");
        SessionReadService.SessionPathView target = requireSession(targetSessionId, "targetSessionId");
        requireDownwardChain(requester, target);
        PolicyRequest request = new PolicyRequest(
                TOOL_SESSION_CONTENT,
                List.of(ToolFaceRegistry.ACTION_READ),
                List.of(target.id().toString()),
                ToolShape.STRUCTURED,
                requester.userId(),
                requester.workspaceId(),
                requester.id().toString(), null, null);
        if (!grantAuthorizationService.allows(request)) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "Tier-2 content read requires an explicit grant");
        }
        return new Tier2Access(true);
    }
    private SessionReadService.SessionPathView requireSession(String rawId, String parameter) {
        UUID id;
        try {
            id = UUID.fromString(rawId);
        } catch (RuntimeException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    parameter + " must be a UUID");
        }
        return sessionReadService.findById(id).orElseThrow(() -> new CpApiException(
                HttpStatus.NOT_FOUND, "NOT_FOUND", "Session not found"));
    }
    private void requireDownwardChain(SessionReadService.SessionPathView requester,
                                      SessionReadService.SessionPathView target) {
        if (!Objects.equals(requester.workspaceId(), target.workspaceId())) {
            throw chainDenied("cross-workspace query");
        }
        Set<UUID> visited = new HashSet<>();
        SessionReadService.SessionPathView cursor = target;
        while (true) {
            if (cursor.id().equals(requester.id())) {
                return;
            }
            if (!visited.add(cursor.id())) {
                throw chainDenied("cyclic provenance");
            }
            UUID parentId = cursor.spawnedFromSessionId();
            UUID parentRunId = cursor.spawnedFromRunId();
            Instant spawnedAt = cursor.spawnedAt();
            String kind = cursor.kind();
            boolean hasParentInfo = parentId != null || parentRunId != null || spawnedAt != null;
            if (kind == null && !hasParentInfo) {
                throw chainDenied("target is not on the requester's chain");
            }
            if (kind == null) {
                throw chainDenied("malformed provenance");
            }
            if (!Session.KIND_SPAWN.equals(kind) && !Session.KIND_FORK.equals(kind)) {
                throw chainDenied("malformed provenance kind");
            }
            if (parentId == null || parentRunId == null || spawnedAt == null) {
                throw chainDenied("incomplete provenance");
            }
            cursor = sessionReadService.findById(parentId).orElseThrow(
                    () -> chainDenied("dangling provenance"));
        }
    }
    private static CpApiException chainDenied(String reason) {
        return new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                "Tiered query chain access denied: " + reason);
    }
}
