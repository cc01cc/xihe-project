package com.cc01cc.p.xihe.cp.agent;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.chat.PrincipalSessionReadService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.entity.Session;
import com.cc01cc.p.xihe.cp.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.entity.WorkspaceAgentId;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.ResourceNamespaces;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.service.AgentSpawnSessionReadService;
import com.cc01cc.p.xihe.cp.service.SessionReadAccess;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Application logic for the privacy-safe Agent governance summary. */
@Service
public class AgentGovernanceService {

    private static final int RUN_LIMIT = 100;

    private final AgentPrincipalRepository principals;
    private final WorkspaceAgentRepository bindings;
    private final PrincipalSessionReadService principalSessions;
    private final SessionParticipantRepository participants;
    private final SessionRepository sessions;
    private final SessionReadAccess sessionReadAccess;
    private final AgentSpawnSessionReadService spawnSessions;
    private final RequesterAuthority requesterAuthority;
    private final NamedParameterJdbcTemplate jdbc;
    private final AuditLogger audit;

    public AgentGovernanceService(AgentPrincipalRepository principals,
                                  WorkspaceAgentRepository bindings,
                                  PrincipalSessionReadService principalSessions,
                                  SessionParticipantRepository participants,
                                  SessionRepository sessions,
                                  SessionReadAccess sessionReadAccess,
                                  AgentSpawnSessionReadService spawnSessions,
                                  RequesterAuthority requesterAuthority,
                                  NamedParameterJdbcTemplate jdbc,
                                  AuditLogger audit) {
        this.principals = principals;
        this.bindings = bindings;
        this.principalSessions = principalSessions;
        this.participants = participants;
        this.sessions = sessions;
        this.sessionReadAccess = sessionReadAccess;
        this.spawnSessions = spawnSessions;
        this.requesterAuthority = requesterAuthority;
        this.jdbc = jdbc;
        this.audit = audit;
    }

    public AgentGovernanceWireView.Governance read(UUID actorId, UUID workspaceId,
                                                   UUID principalId) {
        requireAuthenticated(actorId);
        PrincipalSessionReadService.Response participation = null;
        CpApiException rosterDenied = null;
        try {
            participation = principalSessions.read(actorId.toString(), workspaceId, principalId,
                    false, PrincipalSessionReadService.MAX_LIMIT);
        } catch (CpApiException denied) {
            if (denied.getStatus() != HttpStatus.FORBIDDEN
                    || !"WORKSPACE_FORBIDDEN".equals(denied.getCode())) {
                throw denied;
            }
            rosterDenied = denied;
        }
        AgentPrincipal principal = principals.findById(principalId).orElse(null);
        if (principal == null) {
            throw rosterDenied == null
                    ? notFound("AGENT_PRINCIPAL_NOT_FOUND", "Agent principal not found")
                    : rosterDenied;
        }
        boolean governanceReader = requesterAuthority.isAgentOwner(
                actorId, principal.getAgentOwnerUserId())
                || requesterAuthority.holdsActionAtom(actorId,
                ToolFaceRegistry.ACTION_AGENT_GOVERNANCE_READ,
                ResourceNamespaces.agentResource(principalId), workspaceId);
        if (rosterDenied != null) {
            if (!governanceReader) {
                throw rosterDenied;
            }
            participation = readParticipation(actorId, workspaceId, principalId);
        }
        WorkspaceAgent binding = bindings.findById(new WorkspaceAgentId(
                principalId.toString(), workspaceId.toString())).orElse(null);

        List<UUID> readableSessionIds = participation.sessions().stream()
                .filter(PrincipalSessionReadService.Row::readable)
                .map(PrincipalSessionReadService.Row::id)
                .toList();
        List<AgentGovernanceWireView.RunSummary> runs =
                readRunSummaries(principalId, readableSessionIds);
        AgentSpawnSessionReadService.Counts delegatedCounts = rosterDenied != null
                ? readDelegatedCounts(workspaceId, principalId)
                : spawnSessions.read(actorId.toString(), workspaceId, principalId,
                        AgentSpawnSessionReadService.DEPTH_ALL, false,
                        AgentSpawnSessionReadService.MAX_LIMIT).counts();

        List<AgentGovernanceWireView.DecisionSummary> decisions = readDecisions(principalId);
        AgentGovernanceWireView.Governance result = new AgentGovernanceWireView.Governance(
                principal.getId(), principal.getName(), principal.getAgentOwnerUserId(),
                principal.getDisabledAt() != null, principal.getDisabledAt(),
                principal.getOrigin(), principal.getDefaultModelProvider(),
                principal.getDefaultModelName(), principal.isAcceptsDelegation(),
                new AgentGovernanceWireView.Binding(workspaceId, binding != null,
                        binding == null ? null : binding.getCapSource()),
                participation.counts(), participation.sessions(), delegatedCounts, runs,
                decisions);
        long readable = participation.sessions().stream()
                .filter(PrincipalSessionReadService.Row::readable)
                .count();
        audit.recordDurableChange(actorId.toString(), workspaceId.toString(),
                "agent_governance_read", "agent_principal", principalId.toString(),
                "sessions=" + participation.counts().all()
                        + ";readable=" + readable
                        + ";redacted=" + (participation.sessions().size() - readable)
                        + ";runs=" + runs.size()
                        + ";decisions=" + decisions.size());
        return result;
    }

    /**
     * Governance readers may see the aggregate roster, but the ordinary session-read service
     * deliberately requires workspace roster authority. Keep that gate unchanged and apply the
     * existing per-session content guard before projecting any title or Run summaries.
     */
    private PrincipalSessionReadService.Response readParticipation(
            UUID actorId, UUID workspaceId, UUID principalId) {
        Map<UUID, String> roleBySession = new LinkedHashMap<>();
        for (String role : List.of(SessionParticipant.ROLE_MEMBER,
                SessionParticipant.ROLE_GUARD)) {
            for (SessionParticipant participant : participants
                    .findByPrincipalKindAndPrincipalIdAndRole(
                            SessionParticipant.KIND_AGENT, principalId, role)) {
                if (participant.getSessionId() != null && participant.getDisabledAt() == null) {
                    roleBySession.putIfAbsent(participant.getSessionId(), role);
                }
            }
        }
        List<Session> cohort = sessions.findAllById(roleBySession.keySet()).stream()
                .filter(session -> workspaceId.toString().equals(session.getWorkspaceId()))
                .filter(session -> !session.isArchived())
                .sorted(Comparator.comparing((Session session) -> session.getCreatedAt() == null
                        ? Instant.EPOCH : session.getCreatedAt()).reversed()
                        .thenComparing(session -> session.getId().toString(),
                                Comparator.reverseOrder()))
                .toList();
        // task-2197: OWNER and the old single-responder role are no longer participant roles; the wire field stays for
        // compatibility of the count shape but is always zero.
        int primary = 0;
        int member = 0;
        int guard = 0;
        for (Session session : cohort) {
            String role = roleBySession.get(session.getId());
            switch (role) {
                case SessionParticipant.ROLE_MEMBER -> member++;
                case SessionParticipant.ROLE_GUARD -> guard++;
                default -> { }
            }
        }
        PrincipalSessionReadService.Counts counts =
                new PrincipalSessionReadService.Counts(cohort.size(), primary, member, guard);
        int pageSize = Math.min(cohort.size(), PrincipalSessionReadService.MAX_LIMIT);
        List<Session> page = cohort.subList(0, pageSize);
        List<PrincipalSessionReadService.Row> rows = new ArrayList<>(pageSize);
        for (Session session : page) {
            boolean readable = canReadSession(actorId, workspaceId, session.getId());
            rows.add(new PrincipalSessionReadService.Row(session.getId(),
                    readable ? session.getTitle() : null, readable, session.isArchived(),
                    roleBySession.get(session.getId()), session.getKind(),
                    session.getSpawnedFromSessionId(), session.getSpawnedAt(),
                    session.getCreatedAt(), session.getUpdatedAt()));
        }
        return new PrincipalSessionReadService.Response(workspaceId, principalId, false, counts,
                rows, cohort.size() > pageSize, PrincipalSessionReadService.MAX_LIMIT);
    }

    private AgentSpawnSessionReadService.Counts readDelegatedCounts(
            UUID workspaceId, UUID principalId) {
        Set<UUID> candidates = participants.findByPrincipalKindAndPrincipalIdAndRole(
                        SessionParticipant.KIND_AGENT, principalId, SessionParticipant.ROLE_MEMBER)
                .stream()
                .filter(participant -> participant.getDisabledAt() == null)
                .map(SessionParticipant::getSessionId)
                .filter(id -> id != null)
                .collect(java.util.stream.Collectors.toSet());
        List<Session> cohort = sessions.findAllById(candidates).stream()
                .filter(session -> workspaceId.toString().equals(session.getWorkspaceId()))
                .filter(session -> Session.KIND_SPAWN.equals(session.getKind()))
                .filter(session -> !session.isArchived())
                .toList();
        Set<UUID> parentIds = cohort.stream()
                .map(Session::getSpawnedFromSessionId)
                .filter(id -> id != null)
                .collect(java.util.stream.Collectors.toSet());
        Map<UUID, Session> parents = new LinkedHashMap<>();
        sessions.findAllById(parentIds).forEach(parent -> parents.put(parent.getId(), parent));
        int direct = (int) cohort.stream().filter(session -> {
            Session parent = parents.get(session.getSpawnedFromSessionId());
            return parent == null || !Session.KIND_SPAWN.equals(parent.getKind());
        }).count();
        return new AgentSpawnSessionReadService.Counts(cohort.size(), direct);
    }

    private boolean canReadSession(UUID actorId, UUID workspaceId, UUID sessionId) {
        try {
            sessionReadAccess.requireReadable(actorId.toString(), workspaceId.toString(),
                    sessionId.toString());
            return true;
        } catch (CpApiException denied) {
            if (denied.getStatus() == HttpStatus.FORBIDDEN
                    || denied.getStatus() == HttpStatus.NOT_FOUND) {
                return false;
            }
            throw denied;
        }
    }

    private List<AgentGovernanceWireView.RunSummary> readRunSummaries(
            UUID principalId, List<UUID> readableSessionIds) {
        if (readableSessionIds.isEmpty()) {
            return List.of();
        }
        MapSqlParameterSource parameters = new MapSqlParameterSource()
                .addValue("principalId", principalId)
                .addValue("sessionIds", readableSessionIds)
                .addValue("limit", RUN_LIMIT);
        return jdbc.query("""
                SELECT id, session_id, status, created_at, terminal_at, trigger_source,
                       origin, parent_run_id, error_code
                FROM chat_runs
                WHERE agent_principal_id = :principalId
                  AND session_id IN (:sessionIds)
                ORDER BY created_at DESC, id DESC
                LIMIT :limit
                """, parameters, (row, index) -> new AgentGovernanceWireView.RunSummary(
                row.getObject("id", UUID.class),
                UUID.fromString(row.getString("session_id")),
                row.getString("status"),
                row.getTimestamp("created_at").toInstant(),
                row.getTimestamp("terminal_at") == null
                        ? null : row.getTimestamp("terminal_at").toInstant(),
                row.getString("trigger_source"),
                row.getString("origin"),
                row.getString("parent_run_id"),
                row.getString("error_code")));
    }

    /**
     * task-1913: the delegated-decision ledger for this Agent, newest first. This is a governance
     * read: every caller who reached {@link #read} already passed the same owner/atom gate, and
     * the ledger stores audit-level identifiers only (no ask body, no prompt, no tool payload).
     */
    private List<AgentGovernanceWireView.DecisionSummary> readDecisions(UUID principalId) {
        MapSqlParameterSource parameters = new MapSqlParameterSource()
                .addValue("principalId", principalId);
        return jdbc.query("""
                SELECT id, principal_id, on_behalf_of_user_id, subject_kind, subject_id,
                       outcome, confidence, reversible, basis_refs::text AS basis_refs_json,
                       reason, created_at
                FROM decision_ledger
                WHERE principal_id = :principalId
                ORDER BY created_at DESC, id DESC
                LIMIT 100
                """, parameters, (row, index) -> new AgentGovernanceWireView.DecisionSummary(
                row.getObject("id", UUID.class),
                row.getObject("principal_id", UUID.class),
                row.getObject("on_behalf_of_user_id", UUID.class),
                row.getString("subject_kind"),
                row.getString("subject_id"),
                row.getString("outcome"),
                row.getBigDecimal("confidence") == null
                        ? 0.0 : row.getBigDecimal("confidence").doubleValue(),
                row.getBoolean("reversible"),
                basisRefs(row.getString("basis_refs_json")),
                row.getString("reason"),
                row.getTimestamp("created_at").toInstant()));
    }

    /** The ledger stores a JSON string array; a malformed value is an outage, not an empty page. */
    private static List<String> basisRefs(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        var node = com.cc01cc.p.xihe.cp.event.TriggerJson.readArray(json);
        List<String> refs = new java.util.ArrayList<>(node.size());
        node.forEach(item -> refs.add(item.asText()));
        return List.copyOf(refs);
    }

    private static void requireAuthenticated(UUID actorId) {
        if (actorId == null) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED",
                    "Authenticated user is required");
        }
    }

    private static CpApiException notFound(String code, String message) {
        return new CpApiException(HttpStatus.NOT_FOUND, code, message);
    }
}
