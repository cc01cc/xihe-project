package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceMemberService;
import com.cc01cc.p.xihe.cp.chat.ChatRunCancellationService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Service
public class AgentSpawnSessionReadService {
    public static final String DEPTH_ALL = "all";
    public static final String DEPTH_DIRECT = "direct";
    public static final int DEFAULT_LIMIT = 100;
    public static final int MAX_LIMIT = 500;
    public static final int MAX_DEPTH = 32;
    private final SessionRepository sessions;
    private final SessionParticipantRepository participants;
    private final ChatRunRepository chatRuns;
    private final WorkspaceMemberService memberService;
    public AgentSpawnSessionReadService(SessionRepository sessions,
                                        SessionParticipantRepository participants,
                                        ChatRunRepository chatRuns,
                                        WorkspaceMemberService memberService) {
        this.sessions = sessions;
        this.participants = participants;
        this.chatRuns = chatRuns;
        this.memberService = memberService;
    }
    public record Row(UUID id, UUID parentSessionId, int depth, boolean direct, boolean readable,
                      String title, boolean archived, String runStatus, boolean active,
                      Instant spawnedAt) {
    }
    public record Counts(int all, int direct) {
    }
    public record Response(UUID workspaceId, UUID principalId, String depth, boolean includeArchived,
                           Counts counts, List<Row> sessions, boolean truncated, int limit) {
        public Response {
            sessions = List.copyOf(sessions);
        }
    }
    private record Candidate(Session session, int depth) {
    }
    @Transactional(readOnly = true)
    public Response read(String actorUserId, UUID workspaceId, UUID principalId, String depthParam,
                         boolean includeArchived, Integer limitParam) {
        String depth = normalizeDepth(depthParam);
        int limit = normalizeLimit(limitParam);
        memberService.requireRosterRead(workspaceId == null ? null : workspaceId.toString(), actorUserId);
        List<Session> cohort = loadCohort(workspaceId, principalId, includeArchived);
        if (cohort.isEmpty()) {
            return new Response(workspaceId, principalId, depth, includeArchived,
                    new Counts(0, 0), List.of(), false, limit);
        }
        List<Candidate> candidates = resolveDepths(cohort);
        int direct = 0;
        for (Candidate candidate : candidates) {
            if (candidate.depth() == 1) {
                direct++;
            }
        }
        Counts counts = new Counts(candidates.size(), direct);
        List<Candidate> selected = new ArrayList<>();
        for (Candidate candidate : candidates) {
            if (DEPTH_DIRECT.equals(depth) && candidate.depth() != 1) {
                continue;
            }
            selected.add(candidate);
        }
        selected.sort(CANDIDATE_ORDER);
        boolean truncated = selected.size() > limit;
        List<Candidate> page = truncated ? List.copyOf(selected.subList(0, limit))
                : List.copyOf(selected);
        Map<UUID, Session> cohortById = new HashMap<>();
        for (Session session : cohort) {
            cohortById.put(session.getId(), session);
        }
        Set<UUID> readable = readableSessionIds(actorUserId, page, cohortById);
        Map<UUID, String> activeStatus = activeRunStatus(page);
        List<Row> rows = new ArrayList<>(page.size());
        for (Candidate candidate : page) {
            Session session = candidate.session();
            boolean canRead = readable.contains(session.getId());
            String status = activeStatus.get(session.getId());
            rows.add(new Row(session.getId(), session.getSpawnedFromSessionId(), candidate.depth(),
                    candidate.depth() == 1, canRead, canRead ? session.getTitle() : null,
                    session.isArchived(), status, status != null, session.getSpawnedAt()));
        }
        return new Response(workspaceId, principalId, depth, includeArchived, counts, rows,
                truncated, limit);
    }
    private static final Comparator<Candidate> CANDIDATE_ORDER = Comparator
            .comparing((Candidate candidate) -> candidate.session().getSpawnedAt() == null
                    ? Instant.EPOCH : candidate.session().getSpawnedAt())
            .reversed()
            .thenComparing(candidate -> candidate.session().getId().toString(),
                    Comparator.reverseOrder());
    private List<Session> loadCohort(UUID workspaceId, UUID principalId, boolean includeArchived) {
        if (workspaceId == null || principalId == null) {
            return List.of();
        }
        List<SessionParticipant> primaries = participants.findByPrincipalKindAndPrincipalIdAndRole(
                SessionParticipant.KIND_AGENT, principalId, SessionParticipant.ROLE_MEMBER);
        if (primaries.isEmpty()) {
            return List.of();
        }
        Set<UUID> candidateIds = new LinkedHashSet<>();
        for (SessionParticipant primary : primaries) {
            if (primary.getSessionId() != null) {
                candidateIds.add(primary.getSessionId());
            }
        }
        if (candidateIds.isEmpty()) {
            return List.of();
        }
        String workspace = workspaceId.toString();
        List<Session> cohort = new ArrayList<>();
        for (Session session : sessions.findAllById(candidateIds)) {
            if (!workspace.equals(session.getWorkspaceId())) {
                continue;
            }
            if (!Session.KIND_SPAWN.equals(session.getKind())) {
                continue;
            }
            if (!includeArchived && session.isArchived()) {
                continue;
            }
            cohort.add(session);
        }
        return cohort;
    }
    private List<Candidate> resolveDepths(List<Session> cohort) {
        Map<UUID, Session> ancestry = loadAncestry(cohort);
        List<Candidate> candidates = new ArrayList<>(cohort.size());
        for (Session session : cohort) {
            candidates.add(new Candidate(session, depthOf(session, ancestry)));
        }
        return candidates;
    }
    private Map<UUID, Session> loadAncestry(List<Session> cohort) {
        Map<UUID, Session> byId = new HashMap<>();
        for (Session session : cohort) {
            byId.put(session.getId(), session);
        }
        Set<UUID> toLoad = new HashSet<>();
        for (Session session : cohort) {
            UUID parent = session.getSpawnedFromSessionId();
            if (parent != null && !byId.containsKey(parent)) {
                toLoad.add(parent);
            }
        }
        int rounds = 0;
        while (!toLoad.isEmpty() && rounds < MAX_DEPTH) {
            rounds++;
            List<Session> batch = sessions.findAllById(toLoad);
            Set<UUID> next = new HashSet<>();
            for (Session ancestor : batch) {
                byId.put(ancestor.getId(), ancestor);
            }
            for (Session ancestor : batch) {
                if (!Session.KIND_SPAWN.equals(ancestor.getKind())) {
                    continue;
                }
                UUID parent = ancestor.getSpawnedFromSessionId();
                if (parent != null && !byId.containsKey(parent)) {
                    next.add(parent);
                }
            }
            toLoad = next;
        }
        return byId;
    }
    private int depthOf(Session session, Map<UUID, Session> ancestry) {
        int depth = 1;
        Set<UUID> seen = new HashSet<>();
        UUID parentId = session.getSpawnedFromSessionId();
        while (parentId != null && seen.add(parentId) && depth < MAX_DEPTH) {
            Session parent = ancestry.get(parentId);
            if (parent == null || !Session.KIND_SPAWN.equals(parent.getKind())) {
                break;
            }
            depth++;
            parentId = parent.getSpawnedFromSessionId();
        }
        return depth;
    }
    private Set<UUID> readableSessionIds(String actorUserId, List<Candidate> page,
                                         Map<UUID, Session> cohortById) {
        if (page.isEmpty()) {
            return Set.of();
        }
        UUID actor = parseUuidOrNull(actorUserId);
        if (actor == null) {
            return Set.of();
        }
        Set<UUID> readable = new HashSet<>();
        List<UUID> ids = new ArrayList<>(page.size());
        for (Candidate candidate : page) {
            UUID sessionId = candidate.session().getId();
            ids.add(sessionId);
            Session session = cohortById.get(sessionId);
            if (session != null && actor.toString().equals(session.getUserId())) {
                readable.add(sessionId);
            }
        }
        List<SessionParticipant> invited =
                participants.findBySessionIdInAndPrincipalKindAndPrincipalIdAndDisabledAtIsNull(
                        ids, SessionParticipant.KIND_HUMAN, actor);
        for (SessionParticipant participant : invited) {
            readable.add(participant.getSessionId());
        }
        return readable;
    }
    private Map<UUID, String> activeRunStatus(List<Candidate> page) {
        if (page.isEmpty()) {
            return Map.of();
        }
        List<String> sessionIds = new ArrayList<>(page.size());
        for (Candidate candidate : page) {
            sessionIds.add(candidate.session().getId().toString());
        }
        List<ChatRun> runs = chatRuns.findBySessionIdInAndStatusIn(sessionIds,
                ChatRunCancellationService.NON_TERMINAL_STATUSES);
        Map<UUID, ChatRun> newest = new HashMap<>();
        for (ChatRun run : runs) {
            UUID sessionId = parseUuidOrNull(run.getSessionId());
            if (sessionId == null) {
                continue;
            }
            ChatRun current = newest.get(sessionId);
            if (current == null || isNewer(run, current)) {
                newest.put(sessionId, run);
            }
        }
        Map<UUID, String> status = new HashMap<>();
        newest.forEach((sessionId, run) -> status.put(sessionId, run.getStatus()));
        return status;
    }
    private static boolean isNewer(ChatRun candidate, ChatRun current) {
        Instant left = candidate.getCreatedAt();
        Instant right = current.getCreatedAt();
        if (left == null) {
            return false;
        }
        if (right == null) {
            return true;
        }
        return left.isAfter(right);
    }
    private static UUID parseUuidOrNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value.trim());
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }
    private static String normalizeDepth(String value) {
        if (value == null || value.isBlank()) {
            return DEPTH_ALL;
        }
        if (DEPTH_ALL.equals(value) || DEPTH_DIRECT.equals(value)) {
            return value;
        }
        throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                "depth must be all or direct");
    }
    private static int normalizeLimit(Integer value) {
        if (value == null) {
            return DEFAULT_LIMIT;
        }
        if (value < 1 || value > MAX_LIMIT) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "limit must be between 1 and " + MAX_LIMIT);
        }
        return value;
    }
}
