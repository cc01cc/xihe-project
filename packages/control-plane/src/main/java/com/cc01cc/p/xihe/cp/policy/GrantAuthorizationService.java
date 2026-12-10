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

/** Loads uncached grant state for one bounded tool-call decision. */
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
    /** task-1591: default-TO ceiling resolution by participant kind (breaks the existing bean cycle). */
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

    /**
     * Checks that an Agent MCP call belongs to the current durable Session/Run/ToolCall tuple.
     *
     * <p>PLAN-0464 T2.2 (supersedes the PLAN-0463 transition semantics in
     * wire-contract.md §6): the verdict is exclusively
     * {@code ChatRun lease + mcp_invocations active + scope}. The legacy
     * legacy operation/item tuple check is gone; with no invocation row the call fails closed.</p>
     */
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

    /**
     * task-1688: a Run-bound decision reads the member's {@code sessionPermission} from the Run's
     * admission snapshot, not the live row. A permission change that lands while the Run is in
     * flight therefore cannot widen (or narrow) that Run; the next Run freezes the new value.
     *
     * <p>The base levels above stay live on purpose: revoking a role/binding tightens immediately,
     * while the frozen member permission can only subtract from that live base. Legacy Run
     * snapshots without a {@code members} array fall back to the live participant row.</p>
     */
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
            // task-1591 / D-1971: a responder that is not the Session default TO may only use a SUBSET of
            // the default TO's binding cap. The leaf hop was skipped below because "the leaf's own binding
            // cap is the layer above" — true only while the leaf identity IS the default TO. Once the
            // identity follows the responder, the default-TO cap must be added explicitly as a ceiling or
            // a MEMBER could mint a second trust source.
            if (request.responderPrincipalId() != null && !request.responderPrincipalId().isBlank()) {
                // task-1591: resolve the default TO as a participant (kind included), never its raw
                // principal id — a HUMAN default responder's id is a users.id with no workspace_agents row.
                // responderFor(sessionId, null) IS the default-TO row (kind included) — one resolver,
                // no parallel lookup method.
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
            // task-1373: the per-session cap copy is gone (V193), so each hop's ceiling is read from
            // the hop's default-TO participant (session_participants) + that principal's CURRENT
            // workspace binding cap — never from a per-session copy. Same reason as D-1865: attaching
            // Session under a foreign ancestor may only ADD a ceiling, never remove one.
            //
            // Two deliberate differences from the old frozen copy (both fail-closed):
            //   * a hop whose principal has no binding row now denies outright (the old NULL snapshot
            //     made `evaluator.parse(null)` throw, which the catch below turned into a refusal);
            //   * the ceiling follows the binding as it is NOW, so narrowing an ancestor binding takes
            //     effect immediately for its descendants (a widening of an ancestor binding also
            //     applies immediately — recorded as Task-1373 behaviour change, not a silent one).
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
            // task-1688: the member may narrow the principal's live base for this Session.
            // NULL = inherit (no extra level); [] = explicit deny-all. The base itself stays live
            // in the levels above, so revoking a role/binding tightens on the next decision while
            // sessionPermission can only subtract.
            Set<GrantIntersectionEvaluator.PermissionAtom> sessionCeiling =
                    sessionCeiling(request, runId);
            if (sessionCeiling != null) {
                permissionPath.add(sessionCeiling);
            }
            // DSD-1509 ②: a live session temporary grant is the one explicit exception to "every
            // level holds the atom". Leaf-only by construction (G3): we read the request's own
            // session and the principal the resolver just walked to, never an ancestor's row.
            return evaluator.allows(request, permissionPath,
                    liveSessionTokens(request, workspaceId, principal.getId()));
        } catch (IllegalArgumentException e) {
            logger.warn("[POLICY] event=grant_evaluation_fail_closed exceptionType={}",
                    e.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * task-1688: resolve the member-scoped ceiling for this decision.
     *
     * <ul>
     *   <li>Run-bound + new-format snapshot: the frozen member entry is authoritative.
     *       {@code null} means inherit base; an empty array denies everything.</li>
     *   <li>Run-bound + legacy snapshot (no {@code members}): fall back to the live row.</li>
     *   <li>No Run: fall back to the live row, as before.</li>
     * </ul>
     *
     * <p>A missing Run, an unreadable snapshot or an unmatched member fails closed: silently
     * dropping the ceiling would let an in-flight Run regain permissions it was not admitted with.
     */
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

    /**
     * The live tokens that may override the per-level holding test for this very session.
     *
     * <p>Read on every decision (the row is cheap and indexed, and nothing caches it), so a revocation
     * takes effect on the next call instead of after {@code cp.capability-cache-ttl-ms}. A missing or
     * malformed session id yields no tokens: an agent tool call always has a session, so "absent" means
     * the request did not come from one and must not inherit a token from somewhere else.</p>
     */
    /**
     * task-1591: the default-TO ceiling by participant kind. AGENT → its workspace binding snapshot;
     * HUMAN → the same permission projection {@code GET /me/permissions} uses, filtered to this
     * workspace. {@code null} means unresolved and the caller denies (fail closed).
     */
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

    /** User-driven UI mutations use only the user principal; Session is an audit container, not an Agent. */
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
            // PLAN-0651: fail closed *and* say so. A missing/blank scope used to escape as a 500
            // (canManage's instance-scope probe passes a null workspace); refusing with a WARN is
            // strictly safer than an unhandled runtime exception on a read path.
            logger.warn("[POLICY] event=grant_user_evaluation_fail_closed exceptionType={} workspaceId={}",
                    e.getClass().getSimpleName(), request.workspaceId());
            return false;
        }
    }

    /**
     * PLAN-0651 (D51-26): {@code null} workspace means <b>instance-scope evaluation</b>, not an
     * error — the instance-only atoms (N1/N10) are asked exactly this way, and a workspace
     * membership precondition does not apply to them. Previously the {@code UUID.fromString(null)}
     * here threw an NPE that escaped {@code allowsUserOnly}'s {@code IllegalArgumentException}
     * handler and surfaced as a 500 on the participant-list read path.
     */
    private boolean isWorkspaceMember(PolicyRequest request) {
        if (request.workspaceId() == null) {
            return true;
        }
        UUID userId = UUID.fromString(request.userId());
        UUID workspaceId = UUID.fromString(request.workspaceId());
        return workspaceRepository.findByIdAndDeletedAtIsNull(workspaceId).isPresent()
                && memberships.isMember(workspaceId, userId);
    }

    /**
     * PLAN-0610 T1.6: the user path reads the scoped union of the role/spawn/template/
     * credential-binding/agent-default sources. Instance-scope rows always participate; a
     * workspace-scope row participates only when it belongs to the request workspace, so a
     * binding in workspace A can never authorize workspace B (P0-1). The retired
     * {@code default}/{@code direct} branches are gone.
     */
    private boolean evaluateUserPath(PolicyRequest request) {
        UUID userId = UUID.fromString(request.userId());
        // PLAN-0651: null workspace = instance-scope evaluation; findScopedGrants then selects
        // only the instance rows (its JPQL keeps the workspace branch unsatisfiable).
        UUID workspaceId = request.workspaceId() == null ? null : UUID.fromString(request.workspaceId());
        Set<GrantIntersectionEvaluator.PermissionAtom> userGrants = evaluator.union(
                grantRepository.findScopedGrants(GrantPrincipalPathResolver.USER, userId,
                        GrantSources.EVALUATION_SOURCES, workspaceId));
        return evaluator.allows(request, List.of(userGrants));
    }
}

