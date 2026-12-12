package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceMemberService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Service
public class PrincipalSessionReadService {
    public static final int DEFAULT_LIMIT = 100;
    public static final int MAX_LIMIT = 500;
    private static final String[] ROLES = {
            SessionParticipant.ROLE_MEMBER,
            SessionParticipant.ROLE_GUARD,
    };
    private final SessionRepository sessions;
    private final SessionParticipantRepository participants;
    private final WorkspaceMemberService memberService;
    public PrincipalSessionReadService(SessionRepository sessions,
                                       SessionParticipantRepository participants,
                                       WorkspaceMemberService memberService) {
        this.sessions = sessions;
        this.participants = participants;
        this.memberService = memberService;
    }
    private record Candidate(Session session, String role) {
    }
    public record Row(UUID id, String title, boolean readable, boolean archived, String role,
                      String kind, UUID spawnedFromSessionId, Instant spawnedAt, Instant createdAt,
                      Instant updatedAt) {
    }
    public record Counts(int all, int member, int guard) {
    }
    public record Response(UUID workspaceId, UUID principalId, boolean includeArchived, Counts counts,
                           List<Row> sessions, boolean truncated, int limit) {
        public Response {
            sessions = List.copyOf(sessions);
        }
    }
    public record HumanCounts(int all, int owned, int participant) {
    }
    public record HumanResponse(UUID workspaceId, UUID subjectUserId, HumanCounts counts,
                                List<Row> sessions, boolean truncated, int limit) {
        public HumanResponse {
            sessions = List.copyOf(sessions);
        }
    }
    @Transactional(readOnly = true)
    public Response read(String actorUserId, UUID workspaceId, UUID principalId,
                         boolean includeArchived, Integer limitParam) {
        int limit = normalizeLimit(limitParam);
        memberService.requireRosterRead(workspaceId == null ? null : workspaceId.toString(),
                actorUserId);
        List<Candidate> cohort = loadCohort(workspaceId, principalId, includeArchived);
        Counts counts = count(cohort);
        if (cohort.isEmpty()) {
            return new Response(workspaceId, principalId, includeArchived, counts, List.of(),
                    false, limit);
        }
        List<Candidate> ordered = new ArrayList<>(cohort);
        ordered.sort(CANDIDATE_ORDER);
        boolean truncated = ordered.size() > limit;
        List<Candidate> page = truncated ? List.copyOf(ordered.subList(0, limit))
                : List.copyOf(ordered);
        Set<UUID> readable = readableSessionIds(actorUserId, page);
        List<Row> rows = new ArrayList<>(page.size());
        for (Candidate candidate : page) {
            Session session = candidate.session();
            boolean canRead = readable.contains(session.getId());
            rows.add(new Row(session.getId(), canRead ? session.getTitle() : null, canRead,
                    session.isArchived(), candidate.role(), session.getKind(),
                    session.getSpawnedFromSessionId(), session.getSpawnedAt(),
                    session.getCreatedAt(), session.getUpdatedAt()));
        }
        return new Response(workspaceId, principalId, includeArchived, counts, rows, truncated, limit);
    }
    @Transactional(readOnly = true)
    public HumanResponse readHuman(String actorUserId, UUID workspaceId, UUID subjectUserId,
                                   Integer limitParam) {
        int limit = normalizeLimit(limitParam);
        memberService.requireRosterRead(workspaceId == null ? null : workspaceId.toString(),
                actorUserId);
        if (workspaceId == null || subjectUserId == null) {
            return new HumanResponse(workspaceId, subjectUserId, new HumanCounts(0, 0, 0),
                    List.of(), false, limit);
        }
        String workspace = workspaceId.toString();
        String subject = subjectUserId.toString();
        Map<UUID, String> roleBySession = new LinkedHashMap<>();
        for (Session owned : sessions
                .findByWorkspaceIdAndUserIdAndArchivedFalseOrderByCreatedAtDesc(workspace, subject)) {
            if (owned.getId() != null) {
                roleBySession.putIfAbsent(owned.getId(), "OWNER");
            }
        }
        for (String role : ROLES) {
            for (SessionParticipant participant
                    : participants.findByPrincipalKindAndPrincipalIdAndRole(
                            SessionParticipant.KIND_HUMAN, subjectUserId, role)) {
                if (participant.getSessionId() != null && participant.getDisabledAt() == null) {
                    roleBySession.putIfAbsent(participant.getSessionId(), role);
                }
            }
        }
        if (roleBySession.isEmpty()) {
            return new HumanResponse(workspaceId, subjectUserId, new HumanCounts(0, 0, 0),
                    List.of(), false, limit);
        }
        List<Candidate> cohort = new ArrayList<>(roleBySession.size());
        for (Session session : sessions.findAllById(roleBySession.keySet())) {
            if (!workspace.equals(session.getWorkspaceId()) || session.isArchived()) {
                continue;
            }
            cohort.add(new Candidate(session, roleBySession.get(session.getId())));
        }
        cohort.sort(CANDIDATE_ORDER);
        int owned = 0;
        for (Candidate candidate : cohort) {
            if ("OWNER".equals(candidate.role())) {
                owned++;
            }
        }
        HumanCounts counts = new HumanCounts(cohort.size(), owned, cohort.size() - owned);
        boolean truncated = cohort.size() > limit;
        List<Candidate> page = truncated ? List.copyOf(cohort.subList(0, limit))
                : List.copyOf(cohort);
        Set<UUID> readable = readableSessionIds(actorUserId, page);
        List<Row> rows = new ArrayList<>(page.size());
        for (Candidate candidate : page) {
            Session session = candidate.session();
            boolean canRead = readable.contains(session.getId());
            rows.add(new Row(session.getId(), canRead ? session.getTitle() : null, canRead,
                    session.isArchived(), candidate.role(), session.getKind(),
                    session.getSpawnedFromSessionId(), session.getSpawnedAt(),
                    session.getCreatedAt(), session.getUpdatedAt()));
        }
        return new HumanResponse(workspaceId, subjectUserId, counts, rows, truncated, limit);
    }
    private static final Comparator<Candidate> CANDIDATE_ORDER = Comparator
            .comparing((Candidate candidate) -> candidate.session().getCreatedAt() == null
                    ? Instant.EPOCH : candidate.session().getCreatedAt())
            .reversed()
            .thenComparing(candidate -> candidate.session().getId().toString(),
                    Comparator.reverseOrder());
    private List<Candidate> loadCohort(UUID workspaceId, UUID principalId, boolean includeArchived) {
        if (workspaceId == null || principalId == null) {
            return List.of();
        }
        Map<UUID, String> roleBySession = new LinkedHashMap<>();
        for (String role : ROLES) {
            for (SessionParticipant participant : participants.findByPrincipalKindAndPrincipalIdAndRole(
                    SessionParticipant.KIND_AGENT, principalId, role)) {
                if (participant.getSessionId() != null && participant.getDisabledAt() == null) {
                    roleBySession.putIfAbsent(participant.getSessionId(), role);
                }
            }
        }
        if (roleBySession.isEmpty()) {
            return List.of();
        }
        String workspace = workspaceId.toString();
        List<Candidate> cohort = new ArrayList<>(roleBySession.size());
        for (Session session : sessions.findAllById(roleBySession.keySet())) {
            if (!workspace.equals(session.getWorkspaceId())) {
                continue;
            }
            if (!includeArchived && session.isArchived()) {
                continue;
            }
            cohort.add(new Candidate(session, roleBySession.get(session.getId())));
        }
        return cohort;
    }
    private static Counts count(List<Candidate> cohort) {
        int member = 0;
        int guard = 0;
        for (Candidate candidate : cohort) {
            switch (candidate.role()) {
                case SessionParticipant.ROLE_MEMBER -> member++;
                case SessionParticipant.ROLE_GUARD -> guard++;
                default -> { }
            }
        }
        return new Counts(cohort.size(), member, guard);
    }
    private Set<UUID> readableSessionIds(String actorUserId, List<Candidate> page) {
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
            Session session = candidate.session();
            ids.add(session.getId());
            if (actor.toString().equals(session.getUserId())) {
                readable.add(session.getId());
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
    static int normalizeLimit(Integer value) {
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
