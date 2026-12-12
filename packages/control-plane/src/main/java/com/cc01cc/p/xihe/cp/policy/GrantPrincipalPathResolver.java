package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.chat.ChatRunStatusReadService;
import com.cc01cc.p.xihe.cp.mcp.entity.McpInvocation;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.mcp.McpInvocationService;
import com.cc01cc.p.xihe.cp.chat.service.SessionReadService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Component
public class GrantPrincipalPathResolver {
    public static final String USER = "user";
    public static final String AGENT_PRINCIPAL = "agent_principal";
    private static final Logger logger = LoggerFactory.getLogger(GrantPrincipalPathResolver.class);
    private final SessionReadService sessionReadService;
    private final ChatRunStatusReadService chatRunStatusReadService;
    private final McpInvocationService mcpInvocationService;
    public GrantPrincipalPathResolver(SessionReadService sessionReadService,
                                      ChatRunStatusReadService chatRunStatusReadService,
                                      McpInvocationService mcpInvocationService) {
        this.sessionReadService = sessionReadService;
        this.chatRunStatusReadService = chatRunStatusReadService;
        this.mcpInvocationService = mcpInvocationService;
    }
    public AgentPath resolveAgent(String userId, String workspaceId, String sessionId) {
        return resolveAgent(userId, workspaceId, sessionId, null, null);
    }
    public AgentPath resolveAgent(String userId, String workspaceId, String sessionId,
                                  String responderPrincipalId, String responderParticipantId) {
        UUID userUuid = parseUuid(userId);
        UUID workspaceUuid = parseUuid(workspaceId);
        SessionReadService.SessionPathView current = sessionReadService.findById(parseUuid(sessionId))
                .orElseThrow(() -> invalidPath("session-missing", sessionId));
        UUID responderUuid = responderPrincipalId == null || responderPrincipalId.isBlank()
                ? null
                : parseUuid(responderPrincipalId);
        if (!hasResolvedPrincipal(current)) {
            throw invalidPath("leaf-principal-missing", sessionId);
        }
        UUID agentPrincipalId = responderUuid != null ? responderUuid : parseUuid(current.agentPrincipalId());
        List<SessionReadService.SessionPathView> reverseSessionPath = new ArrayList<>();
        Set<UUID> visited = new HashSet<>();
        while (true) {
            UUID currentId = current.id();
            if (!userUuid.equals(parseUuid(current.userId()))
                    || !workspaceUuid.equals(parseUuid(current.workspaceId()))) {
                throw invalidPath("chain-scope-mismatch", sessionId);
            }
            if (!hasResolvedPrincipal(current)) {
                throw invalidPath("chain-node-principal-missing", sessionId, "node=" + currentId);
            }
            if (!visited.add(currentId)) {
                throw invalidPath("chain-cycle", sessionId);
            }
            reverseSessionPath.add(current);
            UUID parentSessionId = current.spawnedFromSessionId();
            UUID parentRunId = current.spawnedFromRunId();
            boolean hasParent = parentSessionId != null || parentRunId != null || current.spawnedAt() != null;
            String kind = current.kind();
            if (kind == null) {
                if (hasParent) {
                    throw invalidPath("root-node-carries-parent-links", sessionId);
                }
                break;
            }
            if (!hasParent || parentSessionId == null || parentRunId == null || current.spawnedAt() == null) {
                throw invalidPath("lineage-incomplete", sessionId);
            }
            if (!Session.KIND_FORK.equals(kind) && !Session.KIND_SPAWN.equals(kind)) {
                throw invalidPath("unknown-kind", sessionId, "kind=" + kind);
            }
            if (Session.KIND_FORK.equals(kind)) {
                SessionReadService.SessionPathView parent = sessionReadService.findById(parentSessionId).orElse(null);
                ChatRunStatusReadService.ChatRunStatusView parentRun = chatRunStatusReadService.findById(parentRunId).orElse(null);
                if ((parent == null) != (parentRun == null)) {
                    throw invalidPath("fork-source-half-present", sessionId);
                }
                if (parent != null && (!parentSessionId.toString().equals(parentRun.sessionId())
                        || !userId.equals(parentRun.userId())
                        || !workspaceId.equals(parentRun.workspaceId())
                        || !userUuid.equals(parseUuid(parent.userId()))
                        || !workspaceUuid.equals(parseUuid(parent.workspaceId()))
                        || !hasResolvedPrincipal(parent))) {
                    throw invalidPath("fork-source-lineage-invalid", sessionId);
                }
                break;
            }
            SessionReadService.SessionPathView parent = sessionReadService.findById(parentSessionId)
                    .orElseThrow(() -> invalidPath("spawn-parent-session-missing", sessionId));
            ChatRunStatusReadService.ChatRunStatusView parentRun = chatRunStatusReadService.findById(parentRunId)
                    .orElseThrow(() -> invalidPath("spawn-parent-run-missing", sessionId));
            if (!parentSessionId.toString().equals(parentRun.sessionId())
                    || !userId.equals(parentRun.userId())
                    || !workspaceId.equals(parentRun.workspaceId())
                    || !userUuid.equals(parseUuid(parent.userId()))
                    || !workspaceUuid.equals(parseUuid(parent.workspaceId()))
                    || !hasResolvedPrincipal(parent)) {
                throw invalidPath("spawn-parent-lineage-invalid", sessionId);
            }
            current = parent;
        }
        Collections.reverse(reverseSessionPath);
        return new AgentPath(agentPrincipalId, List.copyOf(reverseSessionPath));
    }
    @Transactional(readOnly = true, isolation = Isolation.READ_COMMITTED, propagation = Propagation.REQUIRES_NEW)
    public Optional<Boolean> validateAgentInvocationContext(String userId, String workspaceId,
                                                            String sessionId, String runId,
                                                            String toolCallId, String toolName) {
        UUID runUuid = parseOptionalUuid(runId);
        UUID toolCallUuid = parseOptionalUuid(toolCallId);
        if (runUuid == null || toolCallUuid == null) {
            return Optional.empty();
        }
        McpInvocationService.InvocationContextView invocation = mcpInvocationService
                .findAgentInvocationContext(runUuid.toString(), toolCallUuid.toString())
                .orElse(null);
        if (invocation == null) {
            return Optional.empty();
        }
        UUID userUuid = parseUuid(userId);
        UUID workspaceUuid = parseUuid(workspaceId);
        UUID sessionUuid = parseUuid(sessionId);
        ChatRunStatusReadService.ChatRunStatusView run = chatRunStatusReadService.findById(runUuid)
                .orElseThrow(() -> invalidPath("run-missing", sessionId));
        if (!ChatRunStatusReadService.isActiveLeaseStatus(run.status())
                || !sessionUuid.equals(parseUuid(run.sessionId()))
                || !userUuid.equals(parseUuid(run.userId()))
                || !workspaceUuid.equals(parseUuid(run.workspaceId()))) {
            throw invalidPath("run-lease-or-scope-invalid", sessionId);
        }
        if (!McpInvocation.STATUS_ACTIVE.equals(invocation.status())
                || !sessionUuid.equals(parseUuid(invocation.sessionId()))
                || !userUuid.equals(parseUuid(invocation.userId()))
                || !workspaceUuid.equals(parseUuid(invocation.workspaceId()))
                || !runUuid.equals(parseUuid(invocation.runId()))
                || (toolName != null && !toolName.equals(invocation.toolName()))) {
            throw invalidPath("invocation-scope-invalid", sessionId);
        }
        resolveAgent(userId, workspaceId, sessionId);
        return Optional.of(Boolean.TRUE);
    }
    private static boolean hasResolvedPrincipal(SessionReadService.SessionPathView node) {
        try {
            return node.agentPrincipalId() != null && UUID.fromString(node.agentPrincipalId()) != null;
        } catch (RuntimeException e) {
            return false;
        }
    }
    private static UUID parseUuid(String value) {
        try {
            return UUID.fromString(value);
        } catch (RuntimeException e) {
            throw invalidPath("uuid-unparsable");
        }
    }
    private static UUID parseOptionalUuid(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value.trim());
        } catch (RuntimeException e) {
            return null;
        }
    }
    private static IllegalArgumentException invalidPath(String reason) {
        return invalidPath(reason, null, null);
    }
    private static IllegalArgumentException invalidPath(String reason, String sessionId) {
        return invalidPath(reason, sessionId, null);
    }
    private static IllegalArgumentException invalidPath(String reason, String sessionId, String detail) {
        logger.warn("[POLICY] event=principal_path_invalid reason={} sessionId={}{}",
                reason, sessionId, detail == null ? "" : " " + detail);
        return new IllegalArgumentException("Session principal path is invalid");
    }
    public record AgentPath(UUID principalId, List<SessionReadService.SessionPathView> sessionPath) {}
}
