package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.chat.entity.ChatApproval;
import com.cc01cc.p.xihe.cp.policy.HookAdvisor;
import com.cc01cc.p.xihe.cp.policy.HookAdvisorRegistry;
import com.cc01cc.p.xihe.cp.policy.HookVerdict;
import com.cc01cc.p.xihe.cp.trigger.TriggerAdvicePort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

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

    private static final Logger logger =
            LoggerFactory.getLogger(ChatTriggerAdviceAdapter.class);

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
        return evaluation(verdicts, presented, (existing, now) ->
                advice.mergePolicySummary(existing, verdicts, now));
    }

    /**
     * task-1912: the assembled-surface advice path. The event payload is exactly what the producer
     * published (the guard advisors read only those fields), and the selected advisor set comes from
     * the durable subscription's {@code advisorKind}. Presentation is returned to the caller; there
     * is no approval row to patch, so the merge arm is a no-op.
     */
    @Override
    public AdviceEvaluation evaluateAssembled(String eventType, Object payload, UUID sessionId,
                                              UUID runId, UUID principalId, UUID workspaceId,
                                              String advisorKind) {
        List<HookAdvisor> selected = advisors.byKind(advisorKind);
        if (selected.isEmpty()) {
            return TriggerAdvicePort.noAdvice();
        }
        JsonNode node = payloadNode(payload);
        if (node == null) {
            logger.warn("[LIFECYCLE] service=cp event=assembled_advice_payload_invalid eventType={}"
                    + " advisorKind={}", eventType, advisorKind);
            return TriggerAdvicePort.noAdvice();
        }
        List<AdviceMergeService.Advice> verdicts = advice.advise(
                eventType, node, sessionId, runId, principalId, workspaceId, selected);
        boolean presented = verdicts != null && verdicts.stream().anyMatch(this::presented);
        return evaluation(verdicts, presented, (existing, now) -> existing);
    }

    private AdviceEvaluation evaluation(List<AdviceMergeService.Advice> verdicts,
                                        boolean presented, Merge merge) {
        Decision decision = presented
                ? presentation(verdicts, merge)
                : Decision.none();
        return new AdviceEvaluation() {
            @Override
            public boolean presented() {
                return presented;
            }

            @Override
            public Decision decision() {
                return decision;
            }

            @Override
            public String mergePolicySummary(String existing, Instant now) {
                return merge.policySummary(existing, now);
            }
        };
    }

    /**
     * The presentation is the first presented verdict of the selected advisor set. Deny wins over
     * allow (the merge service already refuses to downgrade a stored deny), and the reason is the
     * advisor's bounded, display-safe text.
     */
    private Decision presentation(List<AdviceMergeService.Advice> verdicts, Merge merge) {
        HookVerdict deny = firstVerdict(verdicts, HookVerdict.DENY);
        HookVerdict allow = firstVerdict(verdicts, HookVerdict.ALLOW);
        HookVerdict chosen = deny != null ? deny : allow;
        if (chosen == null) {
            return Decision.none();
        }
        return new Decision(true, chosen.decision(), chosen.reason());
    }

    private static HookVerdict firstVerdict(List<AdviceMergeService.Advice> verdicts,
                                            String decision) {
        if (verdicts == null) {
            return null;
        }
        for (AdviceMergeService.Advice value : verdicts) {
            if (value != null && value.verdict() != null
                    && decision.equals(value.verdict().decision())) {
                return value.verdict();
            }
        }
        return null;
    }

    private static JsonNode payloadNode(Object payload) {
        if (payload == null) {
            return null;
        }
        if (payload instanceof JsonNode node) {
            return node;
        }
        if (payload instanceof com.cc01cc.p.xihe.cp.event.TriggerRecords.EventFact fact) {
            return fact.payload();
        }
        return null;
    }

    /** A lazy merge arm so the assembled path never computes an approval patch it cannot use. */
    interface Merge {
        String policySummary(String existing, Instant now);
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
        return TriggerAdvicePort.noAdvice();
    }

    private static Instant timestamp(Timestamp value) {
        return value == null ? null : value.toInstant();
    }
}
