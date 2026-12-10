package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.chat.PrincipalSessionReadService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Privacy-safe aggregate for one human subject inside one Workspace.
 *
 * <p>The session list is delegated to {@link PrincipalSessionReadService#readHuman}: that service
 * owns the roster gate and the per-session content guard, so an unreadable title never enters this
 * response. Approval, task and delegated-decision projections are counts only; their bodies and
 * tool arguments never leave their durable stores through this face.</p>
 */
@Service
public class HumanSubjectSummaryService {

    private final PrincipalSessionReadService sessions;
    private final NamedParameterJdbcTemplate jdbc;
    private final AuditLogger audit;

    public HumanSubjectSummaryService(PrincipalSessionReadService sessions,
                                      NamedParameterJdbcTemplate jdbc,
                                      AuditLogger audit) {
        this.sessions = sessions;
        this.jdbc = jdbc;
        this.audit = audit;
    }

    public record SessionSummary(PrincipalSessionReadService.HumanCounts counts,
                                 java.util.List<PrincipalSessionReadService.Row> sessions,
                                 boolean truncated, int limit) {
        public SessionSummary {
            sessions = java.util.List.copyOf(sessions);
        }
    }

    public record ApprovalCounts(long all, long pending, long approved, long rejected,
                                 long expired) {
    }

    public record TaskCounts(long all, long pending, long inProgress, long completed) {
    }

    public record DecisionCounts(long all, long allow, long deny, long defer) {
    }

    public record Summary(UUID workspaceId, UUID subjectUserId, SessionSummary sessions,
                          ApprovalCounts approvals, TaskCounts tasks, DecisionCounts decisions) {
    }

    public Summary read(UUID actorId, UUID workspaceId, UUID subjectUserId) {
        if (actorId == null) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED",
                    "Authenticated user is required");
        }
        if (workspaceId == null || subjectUserId == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "workspaceId and memberId must be UUIDs");
        }

        PrincipalSessionReadService.HumanResponse participation = sessions.readHuman(
                actorId.toString(), workspaceId, subjectUserId,
                PrincipalSessionReadService.MAX_LIMIT);
        ApprovalCounts approvals = approvals(workspaceId, subjectUserId);
        TaskCounts tasks = tasks(workspaceId, subjectUserId);
        DecisionCounts decisions = decisions(workspaceId, subjectUserId);
        Summary summary = new Summary(workspaceId, subjectUserId,
                new SessionSummary(participation.counts(), participation.sessions(),
                        participation.truncated(), participation.limit()),
                approvals, tasks, decisions);

        long readable = participation.sessions().stream()
                .filter(PrincipalSessionReadService.Row::readable)
                .count();
        audit.recordDurableChange(actorId.toString(), workspaceId.toString(),
                "human_subject_summary_read", "user", subjectUserId.toString(),
                "sessions=" + participation.counts().all()
                        + ";readable=" + readable
                        + ";redacted=" + (participation.sessions().size() - readable)
                        + ";approvals=" + approvals.all()
                        + ";tasks=" + tasks.all()
                        + ";decisions=" + decisions.all());
        return summary;
    }

    private ApprovalCounts approvals(UUID workspaceId, UUID subjectUserId) {
        Map<String, Long> byState = groupedCounts("""
                SELECT state AS bucket, count(*) AS total
                FROM approval_requests
                WHERE workspace_id = :workspaceId AND user_id = :subjectUserId
                GROUP BY state
                """, params(workspaceId, subjectUserId));
        long pending = value(byState, "pending") + value(byState, "dispatching")
                + value(byState, "dispatch_unknown");
        return new ApprovalCounts(sum(byState), pending, value(byState, "approved"),
                value(byState, "rejected"), value(byState, "expired"));
    }

    private TaskCounts tasks(UUID workspaceId, UUID subjectUserId) {
        Map<String, Long> byStatus = groupedCounts("""
                SELECT status AS bucket, count(*) AS total
                FROM workspace_tasks
                WHERE workspace_id = :workspaceId
                  AND owner_kind = 'human'
                  AND owner_principal_id = :subjectUserId
                  AND status <> 'deleted'
                GROUP BY status
                """, params(workspaceId, subjectUserId));
        return new TaskCounts(sum(byStatus), value(byStatus, "pending"),
                value(byStatus, "in_progress"), value(byStatus, "completed"));
    }

    /**
     * The decision record has no workspace column. The workspace is derived from the approval or question
     * row named by {@code subject_id}; an unreadable/unscoped subject is not counted here.
     */
    private DecisionCounts decisions(UUID workspaceId, UUID subjectUserId) {
        MapSqlParameterSource parameters = params(workspaceId, subjectUserId)
                .addValue("workspaceText", workspaceId.toString());
        Map<String, Long> byOutcome = groupedCounts("""
                SELECT d.outcome AS bucket, count(*) AS total
                FROM decision_records d
                WHERE d.on_behalf_of_user_id = :subjectUserId
                  AND (
                    (d.subject_kind = 'approval' AND EXISTS (
                        SELECT 1 FROM approval_requests a
                        WHERE a.request_id::text = d.subject_id
                          AND a.workspace_id = :workspaceId))
                    OR
                    (d.subject_kind = 'user_question' AND EXISTS (
                        SELECT 1 FROM user_questions q
                        JOIN sessions s ON s.id = q.session_id
                        WHERE q.id::text = d.subject_id
                          AND s.workspace_id = :workspaceText))
                  )
                GROUP BY d.outcome
                """, parameters);
        return new DecisionCounts(sum(byOutcome), value(byOutcome, "allow"),
                value(byOutcome, "deny"), value(byOutcome, "defer"));
    }

    private Map<String, Long> groupedCounts(String sql, MapSqlParameterSource parameters) {
        Map<String, Long> counts = new HashMap<>();
        for (Map<String, Object> row : jdbc.queryForList(sql, parameters)) {
            Object bucket = row.get("bucket");
            Object total = row.get("total");
            if (bucket instanceof String key && total instanceof Number value) {
                counts.put(key, value.longValue());
            }
        }
        return counts;
    }

    private static MapSqlParameterSource params(UUID workspaceId, UUID subjectUserId) {
        return new MapSqlParameterSource()
                .addValue("workspaceId", workspaceId)
                .addValue("subjectUserId", subjectUserId);
    }

    private static long value(Map<String, Long> counts, String key) {
        return counts.getOrDefault(key, 0L);
    }

    private static long sum(Map<String, Long> counts) {
        return counts.values().stream().mapToLong(Long::longValue).sum();
    }
}
