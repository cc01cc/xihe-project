package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.repository.ChatApprovalRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserQuestionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import java.util.List;

@Component
public class SessionRunConcurrencyGate {
    static final int DEFAULT_MAX_CONCURRENT_RUNS = 2;
    static final int MAX_CONCURRENT_RUNS_CEILING = 4;
    static final String CONFIG_DOMAIN = "agent-config";
    static final String CONFIG_KEY = "maxConcurrentRunsPerSession";
    private static final List<String> APPROVAL_LIVE_STATES =
            List.of("pending", "dispatching", "dispatch_unknown");
    private static final String AWAITING_CHILD_STATUS = "awaiting_child";
    private static final Logger logger = LoggerFactory.getLogger(SessionRunConcurrencyGate.class);
    private final ChatRunRepository chatRuns;
    private final UserQuestionRepository questions;
    private final ChatApprovalRepository approvals;
    private final RunDispatchQueue dispatchQueue;
    private final ConfigService configService;
    public SessionRunConcurrencyGate(ChatRunRepository chatRuns,
                                     UserQuestionRepository questions,
                                     ChatApprovalRepository approvals,
                                     RunDispatchQueue dispatchQueue,
                                     ConfigService configService) {
        this.chatRuns = chatRuns;
        this.questions = questions;
        this.approvals = approvals;
        this.dispatchQueue = dispatchQueue;
        this.configService = configService;
    }
    int maxConcurrentRuns() {
        try {
            String configured = configService == null ? null
                    : configService.resolve(CONFIG_DOMAIN, CONFIG_KEY, null, null);
            if (configured == null) {
                return DEFAULT_MAX_CONCURRENT_RUNS;
            }
            int parsed = Integer.parseInt(configured.trim());
            if (parsed < 1 || parsed > MAX_CONCURRENT_RUNS_CEILING) {
                logger.warn("[LIFECYCLE] service=cp event=chat_session_run_cap_invalid configured={} fallback={}",
                        configured, DEFAULT_MAX_CONCURRENT_RUNS);
                return DEFAULT_MAX_CONCURRENT_RUNS;
            }
            return parsed;
        } catch (RuntimeException unreadable) {
            logger.warn("[LIFECYCLE] service=cp event=chat_session_run_cap_unreadable failureType={} fallback={}",
                    unreadable.getClass().getSimpleName(), DEFAULT_MAX_CONCURRENT_RUNS);
            return DEFAULT_MAX_CONCURRENT_RUNS;
        }
    }
    private boolean isWaiting(ChatRun run) {
        if (AWAITING_CHILD_STATUS.equals(run.getStatus())) {
            return false;
        }
        if ("awaiting_approval".equals(run.getStatus())) {
            return true;
        }
        if (questions.existsByRunIdAndState(run.getId(), "pending")) {
            return true;
        }
        return !approvals.findByRunIdAndStateIn(run.getId().toString(), APPROVAL_LIVE_STATES).isEmpty();
    }
    int admissionOccupancy(String sessionId) {
        int occupancy = 0;
        for (ChatRun run : chatRuns.findBySessionIdAndStatusIn(
                sessionId, ChatRunCancellationService.NON_TERMINAL_STATUSES)) {
            if (!isWaiting(run)) {
                occupancy++;
            }
        }
        return occupancy;
    }
    int executingCount(String sessionId) {
        int executing = 0;
        for (ChatRun run : chatRuns.findBySessionIdAndStatusIn(
                sessionId, ChatRunCancellationService.NON_TERMINAL_STATUSES)) {
            if (isWaiting(run)) {
                continue;
            }
            if (dispatchQueue.isParked(sessionId, run.getId().toString())) {
                continue;
            }
            executing++;
        }
        return executing;
    }
    boolean canResume(String sessionId, String runId) {
        int otherExecuting = 0;
        for (ChatRun run : chatRuns.findBySessionIdAndStatusIn(
                sessionId, ChatRunCancellationService.NON_TERMINAL_STATUSES)) {
            if (runId.equals(run.getId().toString())) {
                continue;
            }
            if (isWaiting(run)) {
                continue;
            }
            if (dispatchQueue.isParked(sessionId, run.getId().toString())) {
                continue;
            }
            otherExecuting++;
        }
        return otherExecuting < maxConcurrentRuns();
    }
    public void requireSlot(String sessionId) {
        int cap = maxConcurrentRuns();
        int occupancy = admissionOccupancy(sessionId);
        if (occupancy >= cap) {
            logger.warn("[LIFECYCLE] service=cp event=chat_session_run_cap_reached "
                    + "sessionId={} occupancy={} cap={}", sessionId, occupancy, cap);
            throw new CpApiException(HttpStatus.CONFLICT, "CHAT_IN_PROGRESS",
                    "Session already has " + occupancy + " in-flight chat run(s); the limit is " + cap);
        }
    }
    boolean hasSlot(String sessionId) {
        return admissionOccupancy(sessionId) < maxConcurrentRuns();
    }
    static void requireActiveParentRunForSpawn(ChatRun parentRun) {
        if (!ChatRunRepository.ACTIVE_LEASE_STATUSES.contains(parentRun.getStatus())) {
            throw new CpApiException(HttpStatus.CONFLICT, "SPAWN_PARENT_RUN_NOT_ACTIVE",
                    "Parent run no longer accepts spawn: " + parentRun.getStatus());
        }
    }
}
