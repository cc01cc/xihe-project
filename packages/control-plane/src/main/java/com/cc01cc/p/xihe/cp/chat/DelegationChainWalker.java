package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

public final class DelegationChainWalker {
    static final int MAX_TRAVERSAL_NODES = 512;
    static final String EDGE_NONE = "none";
    static final String EDGE_SPAWN = "spawn";
    static final String EDGE_WAKE = "wake";
    static final String REASON_ANCESTOR_MISSING = "ancestor_missing";
    static final String REASON_TREE_BROKEN = "tree_broken";
    private final SessionRepository sessionRepository;
    private final ChatRunRepository chatRunRepository;
    private final SessionParticipantRepository participantRepository;
    public DelegationChainWalker(SessionRepository sessionRepository,
                                 ChatRunRepository chatRunRepository,
                                 SessionParticipantRepository participantRepository) {
        this.sessionRepository = sessionRepository;
        this.chatRunRepository = chatRunRepository;
        this.participantRepository = participantRepository;
    }
    public record Hop(UUID nodeId, UUID sessionId, String edge, String principalId) {}
    public record ChainWalk(List<Hop> hops, int spawnHops, List<String> principalPath) {}
    public static final class AncestorMissingException extends RuntimeException {
        private final String reason;
        private AncestorMissingException(String reason, String detail) {
            super(detail);
            this.reason = reason;
        }
        public String reason() {
            return reason;
        }
    }
    public ChainWalk walkFromSession(Session start) {
        List<Hop> hops = new ArrayList<>();
        List<String> principalPath = new ArrayList<>();
        Set<UUID> visited = new HashSet<>();
        Session current = start;
        String edge = EDGE_NONE;
        int spawnHops = 0;
        while (true) {
            if (!visited.add(current.getId()) || hops.size() >= MAX_TRAVERSAL_NODES) {
                throw broken("session cycle or traversal cap at " + current.getId());
            }
            String sessionPrincipalId = participantRepository.defaultToPrincipalId(current.getId())
                    .map(UUID::toString).orElse(null);
            hops.add(new Hop(current.getId(), current.getId(), edge, sessionPrincipalId));
            principalPath.add(sessionPrincipalId);
            if (!Session.KIND_SPAWN.equals(current.getKind())) {
                break;
            }
            UUID up = current.getSpawnedFromSessionId();
            if (up == null) {
                throw broken("spawn session without provenance " + current.getId());
            }
            current = sessionRepository.findById(up)
                    .orElseThrow(() -> missing("spawn ancestor session " + up));
            edge = EDGE_SPAWN;
            spawnHops++;
        }
        return new ChainWalk(List.copyOf(hops), spawnHops,
                java.util.Collections.unmodifiableList(principalPath));
    }
    public ChainWalk walkFromRun(ChatRun start) {
        List<Hop> hops = new ArrayList<>();
        List<String> principalPath = new ArrayList<>();
        Set<UUID> visited = new HashSet<>();
        ChatRun current = start;
        String edge = EDGE_NONE;
        int spawnHops = 0;
        while (true) {
            if (!visited.add(current.getId()) || hops.size() >= MAX_TRAVERSAL_NODES) {
                throw broken("run cycle or traversal cap at " + current.getId());
            }
            UUID sessionId = UUID.fromString(current.getSessionId());
            Session session = sessionRepository.findById(sessionId)
                    .orElseThrow(() -> missing("run session " + sessionId));
            UUID runPrincipalId = current.getAgentPrincipalId();
            String principalId = runPrincipalId == null ? null : runPrincipalId.toString();
            hops.add(new Hop(current.getId(), sessionId, edge, principalId));
            principalPath.add(principalId);
            String parentRunId;
            String nextEdge;
            if (ChatRun.ORIGIN_SPAWN.equals(current.getOrigin())) {
                parentRunId = current.getWaitingOnRunId();
                if (parentRunId == null) {
                    UUID fromRun = session.getSpawnedFromRunId();
                    parentRunId = fromRun == null ? null : fromRun.toString();
                }
                if (parentRunId == null) {
                    throw broken("spawn run without a waiting link " + current.getId());
                }
                nextEdge = EDGE_SPAWN;
            } else if (current.getParentRunId() != null) {
                parentRunId = current.getParentRunId();
                nextEdge = EDGE_WAKE;
            } else if (Session.KIND_SPAWN.equals(session.getKind())) {
                UUID fromRun = session.getSpawnedFromRunId();
                if (fromRun == null) {
                    throw broken("spawn session without provenance " + sessionId);
                }
                parentRunId = fromRun.toString();
                nextEdge = EDGE_SPAWN;
            } else {
                break;
            }
            final String ancestorRef = parentRunId;
            current = chatRunRepository.findById(UUID.fromString(ancestorRef))
                    .orElseThrow(() -> missing("ancestor run " + ancestorRef));
            edge = nextEdge;
            if (EDGE_SPAWN.equals(nextEdge)) {
                spawnHops++;
            }
        }
        return new ChainWalk(List.copyOf(hops), spawnHops,
                java.util.Collections.unmodifiableList(principalPath));
    }
    private static AncestorMissingException missing(String detail) {
        return new AncestorMissingException(REASON_ANCESTOR_MISSING, detail);
    }
    private static AncestorMissingException broken(String detail) {
        return new AncestorMissingException(REASON_TREE_BROKEN, detail);
    }
}
