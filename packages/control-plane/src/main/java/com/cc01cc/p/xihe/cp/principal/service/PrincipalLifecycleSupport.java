package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.auth.AgentRunTokenService;
import com.cc01cc.p.xihe.cp.chat.ChatRunCancellationService;
import com.cc01cc.p.xihe.cp.chat.SseEmitterManager;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.scheduled.WakeScheduleProjectionService;
import com.cc01cc.p.xihe.cp.policy.AuthzContext;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.policy.PolicyRequest;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.policy.ToolShape;
import tools.jackson.databind.JsonNode;
import org.springframework.http.HttpStatus;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

class PrincipalLifecycleSupport {
    private final AgentPrincipalService s;
    private AgentLifecycleService agentLifecycle;
    private AuthzContext authz;
    private ChatRunRepository runs;
    private SessionParticipantRepository participants;
    private AgentRunTokenService runTokens;
    private ChatRunCancellationService cancellations;
    private WakeScheduleProjectionService wakeProjections;
    private SseEmitterManager sse;
    PrincipalLifecycleSupport(AgentPrincipalService s) {
        this.s = s;
    }
    void setLifecycleCollaborators(AgentLifecycleService lifecycle, AuthzContext authz,
                                   ChatRunRepository runs, SessionParticipantRepository participants,
                                   AgentRunTokenService runTokens,
                                   ChatRunCancellationService cancellations,
                                   WakeScheduleProjectionService wakeProjections,
                                   SseEmitterManager sse) {
        this.agentLifecycle = lifecycle;
        this.authz = authz;
        this.runs = runs;
        this.participants = participants;
        this.runTokens = runTokens;
        this.cancellations = cancellations;
        this.wakeProjections = wakeProjections;
        this.sse = sse;
    }
    public boolean disablePrincipal(String actorUserId, UUID principalId) {
        return setLifecycle(actorUserId, principalId, false);
    }
    public boolean enablePrincipal(String actorUserId, UUID principalId) {
        return setLifecycle(actorUserId, principalId, true);
    }
    private UUID parseActor(String actorUserId) {
        return parseUuid(actorUserId, "INVALID_ACTOR");
    }
    boolean setLifecycle(String actorUserId, UUID principalId, boolean enable) {
        UUID actorId = parseUuid(actorUserId, "INVALID_ACTOR");
        requireUser(actorId);
        if (agentLifecycle == null || runs == null || participants == null || runTokens == null
                || cancellations == null || wakeProjections == null || sse == null) {
            throw new CpApiException(HttpStatus.CONFLICT, "AGENT_LIFECYCLE_UNAVAILABLE",
                    "Agent lifecycle collaborators are unavailable");
        }
        if (enable) {
            return agentLifecycle.enable(actorId, principalId);
        }
        return agentLifecycle.disable(actorId, principalId);
    }
    void requireLifecycleAuthority(UUID actorId, AgentPrincipal principal) {
        if (holdsAgentPrincipalManagementAtom(actorId)) {
            return;
        }
        if (principal.getAgentOwnerUserId() != null
                && principal.getAgentOwnerUserId().equals(actorId)) {
            return;
        }
        for (UUID workspaceId : boundWorkspaceIds(principal.getId())) {
            if (s.requesterAuthority.holdsActionAtom(actorId,
                    ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_AGENTS, workspaceId)) {
                return;
            }
        }
        s.requesterAuthority.logActionAtomDenied(
                ToolFaceRegistry.ACTION_MANAGE_AGENT_PRINCIPALS, actorId, null);
        throw new CpApiException(HttpStatus.FORBIDDEN, "AGENT_PRINCIPAL_MANAGE_FORBIDDEN",
                "Only its creator, a holder of MANAGE_AGENT_PRINCIPALS, or an "
                        + "administrator of a workspace that binds this agent principal may "
                        + "change it");
    }
    List<UUID> boundWorkspaceIds(UUID principalId) {
        return s.workspaceAgentRepository.findByIdPrincipalId(principalId).stream()
                .map(binding -> binding.getId().getWorkspaceId())
                .filter(Objects::nonNull)
                .toList();
    }
    void requireUser(UUID userId) {
        if (!s.authService.userExists(userId)) {
            throw new CpApiException(
                    HttpStatus.NOT_FOUND, "USER_NOT_FOUND", "User not found");
        }
    }
    void requireWorkspaceMember(UUID userId, UUID workspaceId) {
        if (!s.workspaceService.isWorkspaceMember(workspaceId.toString(), userId.toString())) {
            throw new CpApiException(HttpStatus.FORBIDDEN,
                    "WORKSPACE_ACCESS_DENIED", "Workspace membership is required");
        }
    }
    void requireWorkspaceAgentManagement(UUID actorId, UUID workspaceId) {
        requireUserAction(actorId, ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_AGENTS,
                workspaceId.toString(), workspaceId);
    }
    boolean isCreatedBy(UUID actorId, AgentPrincipal principal) {
        return principal.getCreatedByUserId() != null
                && principal.getCreatedByUserId().equalsIgnoreCase(actorId.toString());
    }
    boolean holdsAgentPrincipalManagementAtom(UUID actorId) {
        return actorId != null && s.requesterAuthority.holdsActionAtom(actorId,
                ToolFaceRegistry.ACTION_MANAGE_AGENT_PRINCIPALS, null);
    }
    void requireUserAction(UUID actorId, String actionClass, String resource,
                                   UUID workspaceId) {
        PolicyRequest request = new PolicyRequest(actionClass.toLowerCase(),
                List.of(actionClass), List.of(resource), ToolShape.OPAQUE,
                actorId.toString(), null, null, null, null);
        if (!s.requesterAuthority.allowsForUser(request, workspaceId)) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", actionClass + " permission is required");
        }
    }
    AgentPrincipal requireActivePrincipal(UUID principalId) {
        return s.availabilityGuard.requireActive(principalId);
    }
    UUID parseUuid(String value, String code) {
        if (value == null || value.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, code, "A valid UUID is required");
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, code, "A valid UUID is required", e);
        }
    }
    String optionalText(JsonNode node, String field) {
        if (node == null) {
            return null;
        }
        JsonNode value = node.get(field);
        return value != null && value.isTextual() && !value.asText().isBlank() ? value.asText() : null;
    }
    static String defaultDetail(UUID principalId) {
        return "principalId=" + AuditLogger.escapeField(principalId.toString());
    }
}
