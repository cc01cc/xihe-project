package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.context.service.EventStoreService;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService;
import com.cc01cc.p.xihe.cp.chat.service.WakeDispatchService;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class WakeChainService {
    private static final Logger logger = LoggerFactory.getLogger(WakeChainService.class);
    static final String EVENT_WAKE_DISPATCH = "wake_dispatch";
    static final int DEFAULT_MAX_DEPTH = 3;
    private final SessionRepository sessionRepository;
    private final SessionParticipantService participantService;
    private final WakeDispatchService wakeDispatchService;
    private final EventStoreService eventStoreService;
    private final ConfigService configService;
    private final ObjectMapper objectMapper;
    private final ChatRunRepository chatRunRepository;
    private final DelegationBudgetService delegationBudgetService;
    private final DelegationChainWalker chainWalker;
    public WakeChainService(SessionRepository sessionRepository,
                            SessionParticipantService participantService,
                            WakeDispatchService wakeDispatchService,
                            EventStoreService eventStoreService,
                            ConfigService configService,
                            ObjectMapper objectMapper,
                            ChatRunRepository chatRunRepository,
                            DelegationBudgetService delegationBudgetService,
                            SessionParticipantRepository participantRepository) {
        this.sessionRepository = sessionRepository;
        this.participantService = participantService;
        this.wakeDispatchService = wakeDispatchService;
        this.eventStoreService = eventStoreService;
        this.configService = configService;
        this.objectMapper = objectMapper;
        this.chatRunRepository = chatRunRepository;
        this.delegationBudgetService = delegationBudgetService;
        this.chainWalker = new DelegationChainWalker(sessionRepository, chatRunRepository,
                participantRepository);
    }
    public List<String> onAssistantContent(String sessionId, String runId, String content) {
        List<SessionParticipantService.ParticipantView> views;
        try {
            views = participantService.list(sessionOwner(sessionId), workspaceOf(sessionId),
                    sessionId).participants();
        } catch (RuntimeException noRoster) {
            logger.warn("[LIFECYCLE] service=cp event=wake_roster_unreadable sessionId={} runId={} failureType={}",
                    sessionId, runId, noRoster.getClass().getSimpleName());
            return List.of();
        }
        Map<UUID, UUID> principalByParticipant = new HashMap<>();
        for (SessionParticipantService.ParticipantView view : views) {
            principalByParticipant.put(view.participantId(), view.principalId());
        }
        List<MentionParser.RosterEntry> roster = views.stream()
                .map(view -> new MentionParser.RosterEntry(view.participantId(),
                        view.principalKind(), view.displayName(), view.role(),
                        view.respondPolicy(), view.disabledAt()))
                .toList();
        MentionParser.ParseResult parsed = MentionParser.parse(content, roster);
        List<String> unresolvedTokens = parsed.unresolvedTokens();
        if (!unresolvedTokens.isEmpty()) {
            Session auditSession = sessionRepository.findById(UUID.fromString(sessionId)).orElse(null);
            for (int index = 0; index < unresolvedTokens.size(); index++) {
                auditUnresolvedMention(sessionId, runId, auditSession);
            }
        }
        List<MentionParser.Mention> links = parsed.all()
                ? roster.stream().filter(MentionParser.RosterEntry::enabled)
                        .map(entry -> new MentionParser.Mention(entry.participantId(),
                                entry.displayName())).toList()
                : parsed.mentions();
        for (MentionParser.Mention link : links) {
            fireNextLink(sessionId, runId, link, principalByParticipant);
        }
        return unresolvedTokens;
    }
    private void fireNextLink(String sessionId, String parentRunId, MentionParser.Mention link,
                              Map<UUID, UUID> principalByParticipant) {
        UUID parentRunUuid;
        try {
            parentRunUuid = UUID.fromString(parentRunId);
        } catch (IllegalArgumentException notUuid) {
            auditRefused(sessionId, link, parentRunId, null, -1, -1, "ancestor_missing",
                    "failureType=" + notUuid.getClass().getSimpleName());
            return;
        }
        ChatRun parentRun = chatRunRepository.findById(parentRunUuid).orElse(null);
        if (parentRun == null) {
            auditRefused(sessionId, link, parentRunId, null, -1, -1, "ancestor_missing", null);
            return;
        }
        DelegationChainWalker.ChainWalk walk;
        try {
            walk = chainWalker.walkFromRun(parentRun);
        } catch (DelegationChainWalker.AncestorMissingException broken) {
            auditRefused(sessionId, link, parentRunId, null, -1, -1, broken.reason(),
                    broken.getMessage());
            return;
        }
        int wakeDepth = walk.hops().size();
        int spawnDepth = walk.spawnHops();
        String rootRunId = walk.hops().getLast().nodeId().toString();
        UUID linkPrincipalId = principalByParticipant.get(link.participantId());
        String cycleKey = linkPrincipalId == null ? null : linkPrincipalId.toString();
        if (cycleKey != null && walk.principalPath().contains(cycleKey)) {
            auditRefused(sessionId, link, parentRunId, rootRunId, wakeDepth, spawnDepth, "cycle",
                    null);
            return;
        }
        if (wakeDepth > maxDepth()) {
            auditRefused(sessionId, link, parentRunId, rootRunId, wakeDepth, spawnDepth,
                    "depth_exceeded", null);
            return;
        }
        SpawnLimit limit = resolveMaxSpawnDepth(walk, rootRunId);
        if (limit.maxSpawnDepth() == null) {
            auditRefused(sessionId, link, parentRunId, rootRunId, wakeDepth, spawnDepth,
                    limit.refusalReason(), limit.detail());
            return;
        }
        if (spawnDepth > limit.maxSpawnDepth()) {
            auditRefused(sessionId, link, parentRunId, rootRunId, wakeDepth, spawnDepth,
                    "delegation_limit_exceeded", null);
            return;
        }
        String childRoundId = "wake:chain:" + parentRunId + ":" + link.participantId();
        WakeDispatchService.WakeFireResult result = wakeDispatchService.fire(
                link.participantId(), "chain", childRoundId, UUID.fromString(sessionId), parentRunId);
        if (result.dispatched()) {
            logger.info("[LIFECYCLE] service=cp event=wake_chain_link parentRunId={} childRunId={} "
                    + "rootRunId={} wakeDepth={} spawnDepth={} participantId={}",
                    parentRunId, result.runId(), rootRunId, wakeDepth, spawnDepth,
                    link.participantId());
        }
    }
    private SpawnLimit resolveMaxSpawnDepth(DelegationChainWalker.ChainWalk walk, String rootRunId) {
        String rootPrincipalId = walk.principalPath().getLast();
        if (rootPrincipalId == null) {
            return new SpawnLimit(null, "root_principal_missing", "rootRunId=" + rootRunId);
        }
        try {
            return new SpawnLimit(delegationBudgetService.maxSpawnDepth(rootPrincipalId,
                    walk.hops().getLast().sessionId().toString(), rootRunId), null, null);
        } catch (CpApiException policyBroken) {
            return new SpawnLimit(null, "policy_unreadable", "code=" + policyBroken.getCode());
        }
    }
    private record SpawnLimit(Integer maxSpawnDepth, String refusalReason, String detail) {}
    private void auditRefused(String sessionId, MentionParser.Mention link, String parentRunId,
                              String rootRunId, int wakeDepth, int spawnDepth, String reason,
                              String detail) {
        Session session = sessionRepository.findById(UUID.fromString(sessionId)).orElse(null);
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("wakeRoundId", "wake:chain:" + (rootRunId == null ? parentRunId : rootRunId));
        payload.put("participantId", link.participantId().toString());
        payload.put("triggerSource", "chain");
        payload.put("outcome", "chain_refused");
        payload.put("parentRunId", parentRunId);
        payload.put("reason", reason);
        if (rootRunId != null) {
            payload.put("rootRunId", rootRunId);
            payload.put("wakeDepth", wakeDepth);
            payload.put("spawnDepth", spawnDepth);
        }
        eventStoreService.append(sessionId, session == null ? null : session.getWorkspaceId(),
                session == null || session.getUserId() == null ? "" : session.getUserId(),
                EVENT_WAKE_DISPATCH, payload);
        logger.warn("[LIFECYCLE] service=cp event=wake_chain_refused sessionId={} participantId={} "
                        + "reason={} parentRunId={} rootRunId={} wakeDepth={} spawnDepth={} detail={}",
                sessionId, link.participantId(), reason, parentRunId, rootRunId,
                wakeDepth, spawnDepth, detail);
    }
    private void auditUnresolvedMention(String sessionId, String runId, Session session) {
        String wakeRoundId = "wake:mention:" + runId;
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("wakeRoundId", wakeRoundId);
        payload.put("participantId", "");
        payload.put("triggerSource", "chain");
        payload.put("outcome", "refused");
        payload.put("reason", "mention_unresolved");
        payload.put("parentRunId", runId);
        eventStoreService.append(sessionId, session == null ? null : session.getWorkspaceId(),
                session == null || session.getUserId() == null ? "" : session.getUserId(),
                EVENT_WAKE_DISPATCH, payload);
        logger.warn("[LIFECYCLE] service=cp event=wake_dispatch sessionId={} runId={} outcome=refused "
                + "reason=mention_unresolved round={}", sessionId, runId, wakeRoundId);
    }
    private int maxDepth() {
        try {
            String configured = configService == null ? null
                    : configService.resolve("agent-config", "wakeChainMaxDepth", null, null);
            if (configured == null) {
                return DEFAULT_MAX_DEPTH;
            }
            int parsed = Integer.parseInt(configured.trim());
            if (parsed < 1) {
                logger.warn("[LIFECYCLE] service=cp event=wake_chain_depth_invalid configured={} fallback={}",
                        configured, DEFAULT_MAX_DEPTH);
                return DEFAULT_MAX_DEPTH;
            }
            return parsed;
        } catch (RuntimeException unreadable) {
            logger.warn("[LIFECYCLE] service=cp event=wake_chain_depth_unreadable failureType={} fallback={}",
                    unreadable.getClass().getSimpleName(), DEFAULT_MAX_DEPTH);
            return DEFAULT_MAX_DEPTH;
        }
    }
    private String sessionOwner(String sessionId) {
        Session session = sessionRepository.findById(UUID.fromString(sessionId)).orElseThrow();
        return session.getUserId();
    }
    private String workspaceOf(String sessionId) {
        Session session = sessionRepository.findById(UUID.fromString(sessionId)).orElseThrow();
        return session.getWorkspaceId();
    }
}
