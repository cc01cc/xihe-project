package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.policy.DelegationPolicyValidator;
import com.cc01cc.p.xihe.cp.policy.DelegationPolicyValidator.DelegationLimits;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import tools.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class DelegationBudgetService {
    private static final Logger logger = LoggerFactory.getLogger(DelegationBudgetService.class);
    static final int MAX_TRAVERSAL_NODES = DelegationChainWalker.MAX_TRAVERSAL_NODES;
    static final int DEFAULT_MAX_COUNT = 8;
    static final int DEFAULT_MAX_DEPTH = 3;
    private static final String CONFIG_DOMAIN = "agent-config";
    private static final String CEILING_MAX_COUNT = "delegationMaxCountCeiling";
    private static final String CEILING_MAX_DEPTH = "delegationMaxDepthCeiling";
    private final SessionRepository sessionRepository;
    private final ChatRunRepository chatRunRepository;
    private final AgentPrincipalService agentPrincipalService;
    private final ConfigService configService;
    private final DelegationChainWalker chainWalker;
    public DelegationBudgetService(SessionRepository sessionRepository,
                                   ChatRunRepository chatRunRepository,
                                   AgentPrincipalService agentPrincipalService,
                                   ConfigService configService,
                                   com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository
                                           participantRepository) {
        this.sessionRepository = sessionRepository;
        this.chatRunRepository = chatRunRepository;
        this.agentPrincipalService = agentPrincipalService;
        this.configService = configService;
        this.chainWalker = new DelegationChainWalker(sessionRepository, chatRunRepository,
                participantRepository);
    }
    public DelegationLimits requireWithinBudget(Session parentSession, ChatRun parentRun, String toolCallId) {
        return evaluate(parentSession, parentRun, toolCallId, DelegationRefusedException.PHASE_POST_APPROVAL);
    }
    public void precheckBeforeApproval(String parentSessionId, String parentRunId, String toolCallId) {
        Session parentSession = sessionRepository.findById(requireUuid(parentSessionId, "parentSessionId"))
                .orElseThrow(DelegationBudgetService::parentNotFound);
        ChatRun parentRun = chatRunRepository.findById(requireUuid(parentRunId, "parentRunId"))
                .orElseThrow(DelegationBudgetService::parentNotFound);
        evaluate(parentSession, parentRun, toolCallId, DelegationRefusedException.PHASE_PRECHECK);
    }
    private static CpApiException parentNotFound() {
        return new CpApiException(HttpStatus.NOT_FOUND, "SPAWN_PARENT_RUN_NOT_FOUND",
                "Parent run or session not found");
    }
    private static UUID requireUuid(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", field + " is required");
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException invalid) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", field + " must be a UUID");
        }
    }
    private DelegationLimits evaluate(Session parentSession, ChatRun parentRun, String toolCallId,
                                      String phase) {
        Walk walk = walkToRoot(parentSession);
        DelegationRefusedException.DelegationAuditContext audit = new DelegationRefusedException
                .DelegationAuditContext(walk.root().getId().toString(), parentSession.getId().toString(),
                parentRun.getId().toString(), toolCallId, walk.rootPrincipalId());
        String rootPrincipalId = walk.rootPrincipalId();
        if (rootPrincipalId == null) {
            throw DelegationRefusedException.policyInvalid("root_without_principal", audit, phase,
                    "the delegation root has no agent principal");
        }
        DelegationLimits limits = effectiveLimits(rootPrincipalId, audit, phase);
        int childDepth = walk.depth() + 1;
        if (limits.maxCount() == 0) {
            throw DelegationRefusedException.disabled(audit, phase, childDepth, limits.maxDepth());
        }
        if (childDepth > limits.maxDepth()) {
            throw DelegationRefusedException.refused("depth_exceeded", audit, phase, childDepth,
                    limits.maxDepth(), 0, limits.maxCount());
        }
        int used = countInFlight(walk.root().getId(), limits.maxCount(), audit);
        if (used >= limits.maxCount()) {
            throw DelegationRefusedException.refused("count_exceeded", audit, phase, childDepth,
                    limits.maxDepth(), used, limits.maxCount());
        }
        logger.debug("[LIFECYCLE] service=cp event=delegation_budget_ok phase={} rootSessionId={} childDepth={} "
                        + "used={} maxDepth={} maxCount={}", phase, walk.root().getId(), childDepth, used,
                limits.maxDepth(), limits.maxCount());
        return limits;
    }
    public int maxSpawnDepth(String rootPrincipalId, String rootSessionId, String rootRunId) {
        DelegationRefusedException.DelegationAuditContext audit = new DelegationRefusedException
                .DelegationAuditContext(rootSessionId, rootSessionId, rootRunId, null, rootPrincipalId);
        return effectiveLimits(rootPrincipalId, audit).maxDepth();
    }
    private record Walk(Session root, int depth, String rootPrincipalId) {}
    public String rootSessionIdOf(Session session) {
        return walkToRoot(session).root().getId().toString();
    }
    private Walk walkToRoot(Session parentSession) {
        DelegationChainWalker.ChainWalk walk;
        try {
            walk = chainWalker.walkFromSession(parentSession);
        } catch (DelegationChainWalker.AncestorMissingException missing) {
            throw ancestorRefused(missing, parentSession);
        }
        Session root = sessionRepository.findById(walk.hops().getLast().nodeId())
                .orElseThrow(() -> treeBroken(parentSession));
        return new Walk(root, walk.spawnHops(), walk.hops().getLast().principalId());
    }
    private static DelegationRefusedException ancestorRefused(
            DelegationChainWalker.AncestorMissingException missing, Session parentSession) {
        logger.warn("[LIFECYCLE] service=cp event=delegation_tree_broken reason={} detail={}",
                missing.reason(), missing.getMessage());
        return DelegationRefusedException.raw(HttpStatus.CONFLICT, ToolRefusalCodes.DELEGATION_POLICY_INVALID,
                "Delegation ancestor is missing: " + missing.getMessage(),
                "{\"reason\":\"" + missing.reason() + "\",\"parentSessionId\":\""
                        + parentSession.getId() + "\"}");
    }
    private DelegationLimits effectiveLimits(String rootPrincipalId,
                                             DelegationRefusedException.DelegationAuditContext audit) {
        return effectiveLimits(rootPrincipalId, audit, DelegationRefusedException.PHASE_POST_APPROVAL);
    }
    private DelegationLimits effectiveLimits(String rootPrincipalId,
                                             DelegationRefusedException.DelegationAuditContext audit,
                                             String phase) {
        JsonNode stored = readStoredPolicy(rootPrincipalId, audit, phase);
        DelegationLimits raw;
        try {
            raw = DelegationPolicyValidator.limits(stored, DEFAULT_MAX_COUNT, DEFAULT_MAX_DEPTH);
        } catch (CpApiException invalid) {
            throw DelegationRefusedException.policyInvalid("policy_invalid", audit, phase, invalid.getMessage());
        }
        int countCeiling = ceiling(CEILING_MAX_COUNT);
        int depthCeiling = ceiling(CEILING_MAX_DEPTH);
        int maxCount = countCeiling > 0 ? Math.min(raw.maxCount(), countCeiling) : raw.maxCount();
        int maxDepth = depthCeiling > 0 ? Math.min(raw.maxDepth(), depthCeiling) : raw.maxDepth();
        return new DelegationLimits(maxCount, maxDepth);
    }
    private JsonNode readStoredPolicy(String rootPrincipalId,
                                      DelegationRefusedException.DelegationAuditContext audit,
                                      String phase) {
        try {
            return agentPrincipalService.readDelegationPolicy(rootPrincipalId);
        } catch (CpApiException missing) {
            if (!"AGENT_PRINCIPAL_NOT_FOUND".equals(missing.getCode())) {
                throw DelegationRefusedException.policyInvalid("policy_unreadable", audit, phase,
                        missing.getMessage());
            }
            logger.warn("[LIFECYCLE] service=cp event=delegation_root_principal_missing rootPrincipalId={} "
                    + "rootSessionId={} fallback=code_defaults", rootPrincipalId, audit.rootSessionId());
            return null;
        }
    }
    private int ceiling(String key) {
        if (configService == null) {
            return 0;
        }
        String configured = configService.resolve(CONFIG_DOMAIN, key, null, null);
        if (configured == null || configured.isBlank()) {
            return 0;
        }
        try {
            int parsed = Integer.parseInt(configured.trim());
            if (parsed < 0) {
                logger.warn("[LIFECYCLE] service=cp event=delegation_ceiling_invalid key={} configured={} "
                        + "fallback=0", key, configured);
                return 0;
            }
            return parsed;
        } catch (NumberFormatException malformed) {
            logger.warn("[LIFECYCLE] service=cp event=delegation_ceiling_invalid key={} configured={} fallback=0",
                    key, configured);
            return 0;
        }
    }
    private int countInFlight(UUID rootId, int stopAt,
                              DelegationRefusedException.DelegationAuditContext audit) {
        return traverseUsage(rootId, stopAt, audit).usedSessions();
    }
    private UsageTraversal traverseUsage(UUID rootId, int stopAt,
                                         DelegationRefusedException.DelegationAuditContext audit) {
        int used = 0;
        int deepestLiveDepth = 0;
        int visited = 0;
        Deque<Map.Entry<UUID, Integer>> queue = new ArrayDeque<>(List.of(Map.entry(rootId, 0)));
        while (!queue.isEmpty()) {
            Map.Entry<UUID, Integer> entry = queue.poll();
            UUID current = entry.getKey();
            int depth = entry.getValue();
            if (++visited > MAX_TRAVERSAL_NODES) {
                logger.warn("[LIFECYCLE] service=cp event=delegation_tree_traversal_capped rootSessionId={} "
                        + "visited={} maxNodes={}", rootId, visited, MAX_TRAVERSAL_NODES);
                throw DelegationRefusedException.policyInvalid("tree_broken", audit,
                        "delegation tree traversal exceeded " + MAX_TRAVERSAL_NODES + " nodes");
            }
            for (Session child : sessionRepository.findBySpawnedFromSessionIdAndKind(current, Session.KIND_SPAWN)) {
                if (chatRunRepository.existsBySessionIdAndStatusIn(child.getId().toString(),
                        ChatRunCancellationService.NON_TERMINAL_STATUSES)) {
                    deepestLiveDepth = Math.max(deepestLiveDepth, depth + 1);
                    if (++used >= stopAt) {
                        return new UsageTraversal(used, deepestLiveDepth);
                    }
                }
                queue.add(Map.entry(child.getId(), depth + 1));
            }
        }
        return new UsageTraversal(used, deepestLiveDepth);
    }
    private record UsageTraversal(int usedSessions, int deepestLiveDepth) {}
    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    public DelegationUsage usageFor(Session session) {
        Walk walk = walkToRoot(session);
        Session root = walk.root();
        String rootPrincipalId = walk.rootPrincipalId();
        DelegationRefusedException.DelegationAuditContext audit = new DelegationRefusedException
                .DelegationAuditContext(root.getId().toString(), session.getId().toString(), null, null,
                rootPrincipalId);
        DelegationLimits limits = effectiveLimits(rootPrincipalId, audit);
        UsageTraversal traversal = traverseUsage(root.getId(), Integer.MAX_VALUE, audit);
        JsonNode stored = readStoredPolicy(rootPrincipalId, audit,
                DelegationRefusedException.PHASE_POST_APPROVAL);
        return new DelegationUsage(root.getId().toString(), traversal.usedSessions(), limits.maxCount(),
                traversal.deepestLiveDepth(), limits.maxDepth(), rootPrincipalId, principalName(rootPrincipalId),
                stored == null ? "code-defaults" : "subject", limits.maxCount() == 0);
    }
    public void requireUsableForDelegation(Session session) {
        DelegationUsage usage = usageFor(session);
        if (usage.disabled()) {
            throw DelegationRefusedException.disabled(auditOf(usage, session), 0, usage.maxDepth());
        }
        if (usage.usedSessions() >= usage.maxCount()) {
            throw DelegationRefusedException.refused("count_exceeded", auditOf(usage, session),
                    usage.currentDepth() + 1, usage.maxDepth(), usage.usedSessions(), usage.maxCount());
        }
    }
    private static DelegationRefusedException.DelegationAuditContext auditOf(DelegationUsage usage,
                                                                             Session session) {
        return new DelegationRefusedException.DelegationAuditContext(
                usage.rootSessionId(), session.getId().toString(), null, null, usage.principalId());
    }
    public record DelegationUsage(String rootSessionId, int usedSessions, int maxCount, int currentDepth,
                                  int maxDepth, String principalId, String principalName, String policySource,
                                  boolean disabled) {}
    private String principalName(String rootPrincipalId) {
        if (rootPrincipalId == null) {
            return null;
        }
        try {
            return agentPrincipalService.readPrincipalName(rootPrincipalId);
        } catch (RuntimeException unreadable) {
            return null;
        }
    }
    private static DelegationRefusedException treeBroken(Session broken) {
        logger.warn("[LIFECYCLE] service=cp event=delegation_tree_broken sessionId={} spawnedFrom={}",
                broken.getId(), broken.getSpawnedFromSessionId());
        return DelegationRefusedException.raw(HttpStatus.CONFLICT, ToolRefusalCodes.DELEGATION_POLICY_INVALID,
                "Delegation tree is broken: a spawn ancestor is missing",
                "{\"reason\":\"tree_broken\",\"parentSessionId\":\"" + broken.getId() + "\"}");
    }
}
