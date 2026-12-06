package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.entity.ChatApproval;
import com.cc01cc.p.xihe.cp.policy.HookAdvisor;
import com.cc01cc.p.xihe.cp.policy.HookAdvisorRegistry;
import com.cc01cc.p.xihe.cp.policy.HookVerdict;
import com.cc01cc.p.xihe.cp.trigger.TriggerAdvicePort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The approval-backed implementation of the generic advice port.
 *
 * <p>The port is event-neutral: it accepts whichever advisor kind the durable subscription named.
 * This adapter only supplies the approval-row lookup and passes the selected advisors to the
 * generic merge service; it does not assume {@code approval.requested} or {@code guard}.</p>
 */
@Component
public class ChatTriggerAdviceAdapter implements TriggerAdvicePort {

    private final JdbcTemplate jdbc;
    private final AdviceMergeService advice;
    private final HookAdvisorRegistry advisors;

    public ChatTriggerAdviceAdapter(JdbcTemplate jdbc, AdviceMergeService advice,
                                    HookAdvisorRegistry advisors) {
        this.jdbc = jdbc;
        this.advice = advice;
        this.advisors = advisors;
    }

    @Override
    public boolean hasAdvisor(String advisorKind) {
        return !advisors.byKind(advisorKind).isEmpty();
    }

    @Override
    public Optional<ApprovalView> findApproval(String requestId) {
        try {
            return jdbc.query("""
                    SELECT request_id, state, policy_summary
                    FROM approval_requests
                    WHERE request_id = ?
                    """, (rs, rowNum) -> new ApprovalView(
                    rs.getObject("request_id", UUID.class).toString(),
                    rs.getString("state"), rs.getString("policy_summary")),
                    UUID.fromString(requestId)).stream().findFirst();
        } catch (IllegalArgumentException invalidRequest) {
            return Optional.empty();
        }
    }

    @Override
    public AdviceEvaluation evaluate(ApprovalView approval, UUID participantId,
                                     UUID workspaceId, String advisorKind) {
        ChatApproval row = load(approval.requestId());
        if (row == null) {
            return noAdvice();
        }
        List<HookAdvisor> selected = advisors.byKind(advisorKind);
        if (selected.isEmpty()) {
            return noAdvice();
        }
        List<AdviceMergeService.Advice> verdicts =
                advice.advise(row, participantId, workspaceId, selected);
        boolean presented = verdicts != null && verdicts.stream().anyMatch(this::presented);
        return new AdviceEvaluation() {
            @Override
            public boolean presented() {
                return presented;
            }

            @Override
            public String mergePolicySummary(String existing, Instant now) {
                return advice.mergePolicySummary(existing, verdicts, now);
            }
        };
    }

    private ChatApproval load(String requestId) {
        try {
            return jdbc.query("""
                    SELECT request_id, run_id, session_id, user_id, workspace_id, tool,
                           action, details, state, expires_at, policy_summary
                    FROM approval_requests
                    WHERE request_id = ?
                    """, (rs, rowNum) -> {
                ChatApproval row = new ChatApproval(
                        rs.getObject("request_id", UUID.class).toString(),
                        rs.getString("run_id"),
                        rs.getString("session_id"),
                        rs.getString("user_id"),
                        rs.getString("workspace_id"),
                        rs.getString("tool"),
                        rs.getString("action"),
                        rs.getString("details"),
                        rs.getString("state"),
                        timestamp(rs.getTimestamp("expires_at")));
                row.setPolicySummary(rs.getString("policy_summary"));
                return row;
            }, UUID.fromString(requestId)).stream().findFirst().orElse(null);
        } catch (IllegalArgumentException invalidRequest) {
            return null;
        }
    }

    private boolean presented(AdviceMergeService.Advice value) {
        return value != null && value.verdict() != null
                && !HookVerdict.ASK.equals(value.verdict().decision());
    }

    private static AdviceEvaluation noAdvice() {
        return new AdviceEvaluation() {
            @Override
            public boolean presented() {
                return false;
            }

            @Override
            public String mergePolicySummary(String existing, Instant now) {
                return existing;
            }
        };
    }

    private static Instant timestamp(Timestamp value) {
        return value == null ? null : value.toInstant();
    }
}
