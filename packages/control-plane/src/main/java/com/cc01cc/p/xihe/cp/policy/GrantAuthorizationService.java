package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.auth.AgentActingUserContextResolver;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.service.AgentAvailabilityGuard;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgentId;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.chat.service.SessionReadService;
import tools.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Service
public class GrantAuthorizationService {
    private static final Logger logger = LoggerFactory.getLogger(GrantAuthorizationService.class);
    private final AuthorizationGrantRepository grantRepository;
    private final ChatRunRepository runRepository;
    private final AgentPrincipalRepository agentPrincipalRepository;
    private final WorkspaceAgentRepository workspaceAgentRepository;
    private final GrantPrincipalPathResolver principalPathResolver;
    private final GrantIntersectionEvaluator evaluator;
    private final WorkspaceRepository workspaceRepository;
    private final WorkspaceMembershipService memberships;
    private final SessionTemporaryGrantStore temporaryGrants;
    private final com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService sessionParticipants;
    private final com.cc01cc.p.xihe.cp.auth.CapabilityProjectionService capabilityProjection;
    private final AgentActingUserContextResolver actingUserContextResolver;
    @org.springframework.beans.factory.annotation.Autowired
    public GrantAuthorizationService(AuthorizationGrantRepository grantRepository,
                                     ChatRunRepository runRepository,
                                     AgentPrincipalRepository agentPrincipalRepository,
                                     WorkspaceAgentRepository workspaceAgentRepository,
                                     GrantPrincipalPathResolver principalPathResolver,
                                     GrantIntersectionEvaluator evaluator,
                                     WorkspaceRepository workspaceRepository,
                                     WorkspaceMembershipService memberships,
                                     SessionTemporaryGrantStore temporaryGrants,
                                     @org.springframework.context.annotation.Lazy
                                     com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService sessionParticipants,
                                     com.cc01cc.p.xihe.cp.auth.CapabilityProjectionService capabilityProjection,
                                     AgentActingUserContextResolver actingUserContextResolver) {
        this.grantRepository = grantRepository;
        this.runRepository = runRepository;
        this.agentPrincipalRepository = agentPrincipalRepository;
        this.workspaceAgentRepository = workspaceAgentRepository;
        this.principalPathResolver = principalPathResolver;
        this.evaluator = evaluator;
        this.workspaceRepository = workspaceRepository;
        this.memberships = memberships;
        this.temporaryGrants = temporaryGrants;
        this.sessionParticipants = sessionParticipants;
        this.capabilityProjection = capabilityProjection;
        this.actingUserContextResolver = actingUserContextResolver;
    }
    public GrantAuthorizationService(AuthorizationGrantRepository grantRepository,
                                     ChatRunRepository runRepository,
                                     AgentPrincipalRepository agentPrincipalRepository,
                                     WorkspaceAgentRepository workspaceAgentRepository,
                                     GrantPrincipalPathResolver principalPathResolver,
                                     GrantIntersectionEvaluator evaluator,
                                     WorkspaceRepository workspaceRepository,
                                     WorkspaceMembershipService memberships,
                                     SessionTemporaryGrantStore temporaryGrants,
                                     @org.springframework.context.annotation.Lazy
                                     com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService sessionParticipants,
                                     com.cc01cc.p.xihe.cp.auth.CapabilityProjectionService capabilityProjection) {
        this(grantRepository, runRepository, agentPrincipalRepository, workspaceAgentRepository,
                principalPathResolver, evaluator, workspaceRepository, memberships, temporaryGrants,
                sessionParticipants, capabilityProjection, null);
    }
    public boolean hasCurrentAgentToolCall(String userId, String workspaceId, String sessionId,
                                           String runId, String toolCallId, String toolName) {
        try {
            Optional<Boolean> invocationVerdict = principalPathResolver.validateAgentInvocationContext(
                    userId, workspaceId, sessionId, runId, toolCallId, toolName);
            if (invocationVerdict.isEmpty()) {
                logger.warn("[POLICY] event=agent_tool_call_context_fail_closed reason=no_invocation runId={}", runId);
                return false;
            }
            return Boolean.TRUE.equals(invocationVerdict.get());
        } catch (IllegalArgumentException e) {
            logger.warn("[POLICY] event=agent_tool_call_context_fail_closed reason={}", e.getMessage());
            return false;
        }
    }
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, propagation = Propagation.REQUIRES_NEW)
    public boolean allows(PolicyRequest request) {
        return allows(request, null);
    }
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, propagation = Propagation.REQUIRES_NEW)
    public boolean allows(PolicyRequest request, String runId) {
        if (request == null) {
            return false;
        }
        try {
            UUID workspaceId = UUID.fromString(request.workspaceId());
            if (workspaceRepository.findByIdAndDeletedAtIsNull(workspaceId).isEmpty()) {
                return false;
            }
            GrantPrincipalPathResolver.AgentPath path = principalPathResolver.resolveAgent(
                    request.userId(), request.workspaceId(), request.sessionId(),
                    request.responderPrincipalId(), request.responderParticipantId());
            AgentPrincipal principal = agentPrincipalRepository.findById(path.principalId())
                    .filter(AgentAvailabilityGuard::isActivelyUsable)
                    .orElseThrow(() -> new IllegalArgumentException("Agent principal is unavailable"));
            WorkspaceAgent binding = workspaceAgentRepository.findById(
                    new WorkspaceAgentId(principal.getId(), workspaceId)).orElse(null);
            if (binding == null) {
                return false;
            }
            List<AuthorizationGrant> principalGrants = grantRepository.findScopedGrants(
                    GrantPrincipalPathResolver.AGENT_PRINCIPAL, principal.getId(),
                    GrantSources.EVALUATION_SOURCES, workspaceId);
            List<Set<GrantIntersectionEvaluator.PermissionAtom>> permissionPath = new ArrayList<>();
            permissionPath.add(evaluator.union(principalGrants));
            permissionPath.add(evaluator.parse(binding.getPermissionsSnapshot()));
            if (AgentPrincipal.DATA_PARTITION_ACTING_USER.equals(principal.getDataPartition())) {
                if (actingUserContextResolver == null) {
                    return false;
                }
                Optional<AgentActingUserContextResolver.ActingUserContext> actingContext;
                try {
                    actingContext = actingUserContextResolver.resolveForPrincipal(principal.getId());
                } catch (CpApiException invalidActingContext) {
                    logger.warn("[POLICY] event=grant_evaluation_fail_closed"
                            + " reason=acting_user_context_invalid code={}", invalidActingContext.getCode());
                    return false;
                }
                if (actingContext.isEmpty()) {
                    return false;
                }
                AgentActingUserContextResolver.ActingUserContext context = actingContext.orElseThrow();
                if (request.userId() == null || request.sessionId() == null
                        || runId == null || runId.isBlank()
                        || !context.actingForUserId().equals(UUID.fromString(request.userId()))
                        || !context.sessionId().equals(UUID.fromString(request.sessionId()))
                        || !context.runId().equals(UUID.fromString(runId))
                        || !Objects.equals(context.workspaceId(), workspaceId)) {
                    return false;
                }
                List<AuthorizationGrant> actingUserGrants = grantRepository.findScopedGrants(
                        GrantPrincipalPathResolver.USER, context.actingForUserId(),
                        GrantSources.EVALUATION_SOURCES, workspaceId);
                permissionPath.add(evaluator.union(actingUserGrants));
            }
            if (request.responderPrincipalId() != null && !request.responderPrincipalId().isBlank()) {
                Optional<com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService.Responder> primary =
                        Optional.ofNullable(sessionParticipants.responderFor(
                                UUID.fromString(request.sessionId()), null));
                if (primary.isEmpty() || primary.get().principalId() == null) {
                    logger.warn("[POLICY] event=grant_evaluation_fail_closed reason=responder_primary_missing"
                            + " sessionId={}", request.sessionId());
                    return false;
                }
                Set<GrantIntersectionEvaluator.PermissionAtom> primaryCeiling =
                        primaryCeiling(primary.get(), workspaceId);
                if (primaryCeiling == null) {
                    logger.warn("[POLICY] event=grant_evaluation_fail_closed reason=responder_primary_binding_missing"
                            + " sessionId={}", request.sessionId());
                    return false;
                }
                permissionPath.add(primaryCeiling);
            }
            for (SessionReadService.SessionPathView hop : path.sessionPath()) {
                if (hop.id().toString().equals(request.sessionId())) {
                    continue; // the leaf's own binding cap is already the layer above
                }
                WorkspaceAgent hopBinding = hop.agentPrincipalId() == null ? null
                        : workspaceAgentRepository.findById(
                                new WorkspaceAgentId(UUID.fromString(hop.agentPrincipalId()), workspaceId))
                                .orElse(null);
                if (hopBinding == null) {
                    logger.warn("[POLICY] event=grant_evaluation_fail_closed reason=ancestor_binding_missing"
                            + " sessionId={}", hop.id());
                    return false;
                }
                permissionPath.add(evaluator.parse(hopBinding.getPermissionsSnapshot()));
            }
            Set<GrantIntersectionEvaluator.PermissionAtom> sessionCeiling =
                    sessionCeiling(request, runId);
            if (sessionCeiling != null) {
                permissionPath.add(sessionCeiling);
            }
            return evaluator.allows(request, permissionPath,
                    liveSessionTokens(request, workspaceId, principal.getId()));
        } catch (IllegalArgumentException e) {
            logger.warn("[POLICY] event=grant_evaluation_fail_closed exceptionType={}",
                    e.getClass().getSimpleName());
            return false;
        }
    }
    private Set<GrantIntersectionEvaluator.PermissionAtom> sessionCeiling(
            PolicyRequest request, String runId) {
        if (runId != null && !runId.isBlank()) {
            UUID runUuid;
            try {
                runUuid = UUID.fromString(runId);
            } catch (IllegalArgumentException invalidRunId) {
                throw new IllegalArgumentException("Run id is not a UUID", invalidRunId);
            }
            ChatRun run = runRepository.findById(runUuid).orElse(null);
            if (run == null) {
                throw new IllegalArgumentException("Run not found for authorization");
            }
            JsonNode snapshot = run.getPermissionSnapshot();
            JsonNode members = snapshot == null ? null : snapshot.get("members");
            if (members != null && members.isArray()) {
                return frozenSessionCeiling(members, request);
            }
        }
        if (request.responderParticipantId() != null
                && !request.responderParticipantId().isBlank()) {
            return sessionParticipants.sessionPermissionCeiling(
                    request.sessionId(), request.responderParticipantId());
        }
        return null;
    }
    private Set<GrantIntersectionEvaluator.PermissionAtom> frozenSessionCeiling(
            JsonNode members, PolicyRequest request) {
        String principalId = request.responderPrincipalId();
        if (principalId == null || principalId.isBlank()) {
            throw new IllegalArgumentException("Run-bound authorization lacks a responder principal");
        }
        JsonNode match = null;
        for (JsonNode member : members) {
            if (!principalId.equals(member.path("principalId").asText(""))) {
                continue;
            }
            String participantId = member.path("participantId").asText("");
            if (request.responderParticipantId() != null
                    && !request.responderParticipantId().isBlank()
                    && !request.responderParticipantId().equals(participantId)) {
                continue;
            }
            if (match != null) {
                throw new IllegalArgumentException("Run snapshot has an ambiguous responder member");
            }
            match = member;
        }
        if (match == null) {
            throw new IllegalArgumentException("Run snapshot has no responder member");
        }
        JsonNode permission = match.get("sessionPermission");
        if (permission == null || permission.isNull()) {
            return null;
        }
        return evaluator.parse(permission);
    }
    private Set<GrantIntersectionEvaluator.PermissionAtom> primaryCeiling(
            com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService.Responder primary,
            UUID workspaceId) {
        if ("AGENT".equals(primary.principalKind())) {
            WorkspaceAgent binding = workspaceAgentRepository.findById(
                    new WorkspaceAgentId(primary.principalId(), workspaceId)).orElse(null);
            return binding == null ? null : evaluator.parse(binding.getPermissionsSnapshot());
        }
        if (!"HUMAN".equals(primary.principalKind())) {
            return null;
        }
        Set<GrantIntersectionEvaluator.PermissionAtom> ceiling = new java.util.LinkedHashSet<>();
        for (com.cc01cc.p.xihe.cp.auth.CapabilityProjectionService.WorkspacePermissions workspace
                : capabilityProjection.permissionsFor(primary.principalId()).workspaces()) {
            if (!workspaceId.toString().equals(workspace.workspaceId())) {
                continue;
            }
            for (com.cc01cc.p.xihe.cp.auth.CapabilityProjectionService.AtomView atom : workspace.permissions()) {
                ceiling.add(new GrantIntersectionEvaluator.PermissionAtom(atom.actionClass(), atom.resource()));
            }
            break;
        }
        return ceiling;
    }
    private List<GrantIntersectionEvaluator.GrantAtom> liveSessionTokens(PolicyRequest request,
                                                                         UUID workspaceId,
                                                                         UUID principalId) {
        if (request.sessionId() == null || request.sessionId().isBlank()) {
            return List.of();
        }
        UUID sessionId;
        try {
            sessionId = UUID.fromString(request.sessionId());
        } catch (IllegalArgumentException e) {
            return List.of();
        }
        return temporaryGrants.tokenAtoms(sessionId, principalId, workspaceId, Instant.now());
    }
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, propagation = Propagation.REQUIRES_NEW)
    public boolean allowsUserOnly(PolicyRequest request) {
        if (request == null) {
            return false;
        }
        try {
            if (!isWorkspaceMember(request)) {
                return false;
            }
            return evaluateUserPath(request);
        } catch (IllegalArgumentException | NullPointerException e) {
            logger.warn("[POLICY] event=grant_user_evaluation_fail_closed exceptionType={} workspaceId={}",
                    e.getClass().getSimpleName(), request.workspaceId());
            return false;
        }
    }
    private boolean isWorkspaceMember(PolicyRequest request) {
        if (request.workspaceId() == null) {
            return true;
        }
        UUID userId = UUID.fromString(request.userId());
        UUID workspaceId = UUID.fromString(request.workspaceId());
        return workspaceRepository.findByIdAndDeletedAtIsNull(workspaceId).isPresent()
                && memberships.isMember(workspaceId, userId);
    }
    private boolean evaluateUserPath(PolicyRequest request) {
        UUID userId = UUID.fromString(request.userId());
        UUID workspaceId = request.workspaceId() == null ? null : UUID.fromString(request.workspaceId());
        Set<GrantIntersectionEvaluator.PermissionAtom> userGrants = evaluator.union(
                grantRepository.findScopedGrants(GrantPrincipalPathResolver.USER, userId,
                        GrantSources.EVALUATION_SOURCES, workspaceId));
        return evaluator.allows(request, List.of(userGrants));
    }
}
