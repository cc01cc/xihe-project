package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.chat.entity.ChatApproval;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.auth.entity.UserQuestion;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.auth.service.InstanceIdentityService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class ChatRunDispatchQueueService {
    private static final Logger logger = LoggerFactory.getLogger(ChatRunDispatchQueueService.class);
    private static final Duration PARK_LEASE_TTL = Duration.ofMinutes(10);
    private final SessionRunConcurrencyGate gate;
    private final RunDispatchQueue queue;
    private final ChatRunRepository runs;
    private final UserQuestionAgentClient questionAgentClient;
    private final InstanceIdentityService identity;
    public ChatRunDispatchQueueService(SessionRunConcurrencyGate gate,
                                       RunDispatchQueue queue,
                                       ChatRunRepository runs,
                                       UserQuestionAgentClient questionAgentClient,
                                       InstanceIdentityService identity) {
        this.gate = gate;
        this.queue = queue;
        this.runs = runs;
        this.questionAgentClient = questionAgentClient;
        this.identity = identity;
    }
    public boolean resumeQuestionOrPark(UserQuestion row, String answer) {
        String sessionId = row.getSessionId().toString();
        String runId = row.getRunId().toString();
        if (gate.canResume(sessionId, runId)) {
            try {
                questionAgentClient.respond(row.getId().toString(), sessionId, runId, answer);
                return true;
            } catch (RuntimeException respondFailed) {
                logger.warn("[LIFECYCLE] service=cp event=chat_run_respond_failed_park_for_replay "
                                + "sessionId={} runId={} failureType={}",
                        sessionId, runId, respondFailed.getClass().getSimpleName());
            }
        }
        if (!parkRunAsQueued(runId, List.of("running", "streaming", "dispatching"))) {
            logger.warn("[LIFECYCLE] service=cp event=chat_run_park_skipped_fallback_respond "
                    + "sessionId={} runId={}", sessionId, runId);
            questionAgentClient.respond(row.getId().toString(), sessionId, runId, answer);
            return true;
        }
        RunDispatchQueue.QuestionResume payload =
                new RunDispatchQueue.QuestionResume(runId, sessionId, row.getId().toString(), answer);
        afterCommit(() -> queue.park(new RunDispatchQueue.Entry(
                runId, sessionId, Instant.now(), payload)));
        logger.info("[LIFECYCLE] service=cp event=chat_run_resume_queued sessionId={} runId={} "
                        + "reason=dispatch_queue_full questionId={}", sessionId, runId, row.getId());
        return false;
    }
    public boolean claimApproval(String sessionId, String runId) {
        return gate.canResume(sessionId, runId);
    }
    public void parkApproval(ChatApproval approval, ApprovalDecision decision, String userId) {
        String sessionId = approval.getSessionId();
        String runId = approval.getRunId();
        RunDispatchQueue.ApprovalResume payload = new RunDispatchQueue.ApprovalResume(
                runId, sessionId, approval.getRequestId().toString(), userId,
                approval.getWorkspaceId(), decision);
        afterCommit(() -> queue.park(new RunDispatchQueue.Entry(
                runId, sessionId, Instant.now(), payload)));
        logger.info("[LIFECYCLE] service=cp event=chat_approval_decision_queued sessionId={} runId={} "
                        + "requestId={}", sessionId, runId, approval.getRequestId());
    }
    public void resumeQuestionNow(RunDispatchQueue.QuestionResume payload) {
        if (!stillParked(payload.runId())) {
            return;
        }
        questionAgentClient.respond(payload.questionId(), payload.sessionId(),
                payload.runId(), payload.answer());
        resumeQueued(payload.runId());
    }
    public boolean removeParked(String runId) {
        return queue.remove(runId);
    }
    public boolean renewParkedLease(String runId) {
        return parkRunAsQueued(runId, List.of("queued"));
    }
    public List<Map<String, Object>> queueView(String sessionId) {
        List<Map<String, Object>> view = new java.util.ArrayList<>();
        int position = 0;
        for (RunDispatchQueue.Entry entry : queue.parkedEntries(sessionId)) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("runId", entry.runId());
            row.put("position", position);
            view.add(row);
            position++;
        }
        return view;
    }
    private boolean stillParked(String runId) {
        ChatRun run = runs.findById(UUID.fromString(runId)).orElse(null);
        if (run == null || !"queued".equals(run.getStatus())) {
            logger.info("[LIFECYCLE] service=cp event=chat_run_queue_entry_dropped runId={} status={}",
                    runId, run == null ? "gone" : run.getStatus());
            return false;
        }
        return true;
    }
    private boolean parkRunAsQueued(String runId, List<String> expectedStatuses) {
        int updated = runs.parkRun(UUID.fromString(runId), expectedStatuses,
                identity.instanceId().toString(), Instant.now().plus(PARK_LEASE_TTL));
        if (updated == 0) {
            logger.info("[LIFECYCLE] service=cp event=chat_run_park_transition_lost runId={}", runId);
            return false;
        }
        return true;
    }
    private void resumeQueued(String runId) {
        int updated = runs.resumeQueuedRun(UUID.fromString(runId),
                identity.instanceId().toString(), Instant.now().plus(PARK_LEASE_TTL));
        if (updated == 0) {
            logger.info("[LIFECYCLE] service=cp event=chat_run_resume_transition_lost runId={}", runId);
        }
    }
    private void afterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }
}
