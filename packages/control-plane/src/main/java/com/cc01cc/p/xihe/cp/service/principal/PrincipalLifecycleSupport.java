package com.cc01cc.p.xihe.cp.service;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.auth.AgentRunTokenService;
import com.cc01cc.p.xihe.cp.chat.ChatRunCancellationService;
import com.cc01cc.p.xihe.cp.chat.SseEmitterManager;
import com.cc01cc.p.xihe.cp.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.scheduled.WakeScheduleProjectionService;
import com.cc01cc.p.xihe.cp.service.principal.AgentLifecycleService;
import com.cc01cc.p.xihe.cp.policy.AuthzContext;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.policy.PolicyRequest;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.policy.ToolShape;
import tools.jackson.databind.JsonNode;
import org.springframework.http.HttpStatus;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * PrincipalLifecycleSupport — split out of {@link AgentPrincipalService} (task-1266 第 1 波).
 *
 * <p>Behavior-neutral move: repositories, transaction boundaries and error codes stay owned by
 * the core service; this class reaches them through {@code s}.</p>
 */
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
        // The core lifecycle service owns the row lock, authority check, audit and all side
        // effects. This support class only keeps the old facade and test seams.
        if (enable) {
            return agentLifecycle.enable(actorId, principalId);
        }
        return agentLifecycle.disable(actorId, principalId);
    }

    void requireLifecycleAuthority(UUID actorId, AgentPrincipal principal) {
        if (holdsAgentPrincipalManagementAtom(actorId)) {
            // (1) instance override channel
            return;
        }
        if (principal.getAgentOwnerUserId() != null
                && principal.getAgentOwnerUserId().equals(actorId)) {
            // (2) D-2002: ownership is the field; created_by is provenance only.
            return;
        }
        for (UUID workspaceId : boundWorkspaceIds(principal.getId())) {
            // (3) the workspace that binds this principal manages it through its own atom
            if (s.requesterAuthority.holdsActionAtom(actorId,
                    ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_AGENTS, workspaceId)) {
                return;
            }
        }
        // PLAN-0651 T1.5 (proposal B): the agent-principal-face denial joins the canonical
        // action_atom_denied stream (the instance atom; workspace channel misses are checked
        // per binding above, and none of the three channels matched — B4: atom layer only).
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
        // PLAN-0651 T1.5 (A1): shared kernel entry (RequesterAuthority#allowsForUser). The scope is
        // passed explicitly because this request carries a null workspace by design; the decision
        // itself is unchanged (same findScopedGrants + same s.evaluator.allows resource/shape matching).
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
