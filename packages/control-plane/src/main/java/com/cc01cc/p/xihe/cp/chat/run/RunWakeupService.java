package com.cc01cc.p.xihe.cp.chat;

import jakarta.persistence.EntityManager;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
public class RunWakeupService {
    public static final String AWAITING_CHILD_STATUS = "awaiting_child";
    private static final Logger logger = LoggerFactory.getLogger(RunWakeupService.class);
    private final ChatRunRepository chatRuns;
    private final ApplicationEventPublisher eventPublisher;
    @Autowired(required = false)
    private SpawnChildJoinProjection childJoins;
    @Autowired(required = false)
    private RunDispatchQueue dispatchQueue;
    @Autowired(required = false)
    private EntityManager entityManager;
    public RunWakeupService(ChatRunRepository chatRuns, ApplicationEventPublisher eventPublisher) {
        this.chatRuns = chatRuns;
        this.eventPublisher = eventPublisher;
    }
    public enum WakeOutcome {
        WOKEN,
        STILL_WAITING,
        NO_WAKEUP
    }
    @EventListener
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onChildRunTerminalized(com.cc01cc.p.xihe.cp.chat.ChatRunTerminalizedEvent event) {
        if (childJoins != null) {
            childJoins.settle(event.runId(), event.status());
        }
        WakeOutcome outcome = wakeParentOfChild(event.runId());
        if (outcome != WakeOutcome.NO_WAKEUP) {
            logger.info("[LIFECYCLE] service=cp event=spawn_parent_wakeup childRunId={} outcome={}",
                    event.runId(), outcome);
        }
    }
    @Transactional
    public WakeOutcome wakeParentOfChild(String childRunId) {
        if (childRunId == null) {
            return WakeOutcome.NO_WAKEUP;
        }
        ChatRun parent = findParentAwaiting(childRunId, null);
        if (parent == null) {
            return WakeOutcome.NO_WAKEUP;
        }
        return wake(parent);
    }
    @Transactional
    public WakeOutcome wakeParentForToolCall(String toolCallId) {
        if (toolCallId == null) {
            return WakeOutcome.NO_WAKEUP;
        }
        ChatRun parent = findParentAwaiting(null, toolCallId);
        if (parent == null) {
            return WakeOutcome.NO_WAKEUP;
        }
        return wake(parent);
    }
    @Transactional
    public WakeOutcome reconcileAfterRestart(ChatRun parent) {
        if (!AWAITING_CHILD_STATUS.equals(parent.getStatus())) {
            return WakeOutcome.NO_WAKEUP;
        }
        if (childJoins != null && childJoins.hasProjection(parent.getId())) {
            return childJoins.hasLiveChildren(parent.getId())
                    ? WakeOutcome.STILL_WAITING : wake(parent);
        }
        if (parent.getAwaitingChildRunId() == null) {
            return WakeOutcome.NO_WAKEUP;
        }
        return wakeOrKeep(parent);
    }
    private WakeOutcome wakeOrKeep(ChatRun parent) {
        ChatRun child = chatRuns.findById(java.util.UUID.fromString(parent.getAwaitingChildRunId()))
                .orElse(null);
        if (child != null && isTerminal(child.getStatus())) {
            return wake(parent);
        }
        return WakeOutcome.STILL_WAITING;
    }
    private WakeOutcome wake(ChatRun parent) {
        if (childJoins != null && childJoins.hasProjection(parent.getId())) {
            if (childJoins.hasLiveChildren(parent.getId())) {
                return WakeOutcome.STILL_WAITING;
            }
            List<SpawnJoinChildResult> childResults;
            try {
                childResults = childJoins.childResultsForParent(parent.getId());
            } catch (RuntimeException invalidJoin) {
                logger.error("[LIFECYCLE] service=cp event=spawn_join_invalid parentRunId={} reason={}",
                        parent.getId(), invalidJoin.getMessage());
                return WakeOutcome.NO_WAKEUP;
            }
            String toolCallId = parent.getAwaitingChildToolCallId();
            if (!childJoins.claimLastChildWake(parent.getId())) {
                return WakeOutcome.NO_WAKEUP;
            }
            if (entityManager != null) {
                entityManager.clear();
            }
            parkThenAnnounce(parent, toolCallId, childResults);
            return WakeOutcome.WOKEN;
        }
        ChatRun locked = chatRuns.findByIdForUpdate(parent.getId()).orElse(null);
        if (locked == null || !AWAITING_CHILD_STATUS.equals(locked.getStatus())) {
            return WakeOutcome.NO_WAKEUP;
        }
        if (childJoins != null && childJoins.hasLiveChildren(locked.getId())) {
            return WakeOutcome.STILL_WAITING;
        }
        String sessionId = locked.getSessionId();
        String parentRunId = locked.getId().toString();
        String toolCallId = locked.getAwaitingChildToolCallId();
        locked.setStatus("queued");
        locked.setAwaitingChildRunId(null);
        locked.setAwaitingChildToolCallId(null);
        chatRuns.save(locked);
        announceWoken(locked, toolCallId);
        return WakeOutcome.WOKEN;
    }
    private void parkThenAnnounce(ChatRun parent, String toolCallId,
                                  List<SpawnJoinChildResult> childResults) {
        String runId = parent.getId().toString();
        String sessionId = parent.getSessionId();
        Runnable action = () -> {
            if (dispatchQueue != null) {
                boolean parked = dispatchQueue.parkIfAbsent(new RunDispatchQueue.Entry(
                        runId, sessionId, Instant.now(),
                        new RunDispatchQueue.SpawnJoinResume(runId, sessionId, childResults)));
                logger.info("[LIFECYCLE] service=cp event=spawn_join_queued runId={} sessionId={} "
                                + "childResults={} parked={}",
                        runId, sessionId, childResults.size(), parked);
            }
            announceWoken(parent, toolCallId);
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            action.run();
                        }
                    });
        } else {
            action.run();
        }
    }
    private void announceWoken(ChatRun run, String toolCallId) {
        String sessionId = run.getSessionId();
        String parentRunId = run.getId().toString();
        eventPublisher.publishEvent(new com.cc01cc.p.xihe.cp.chat.ChatRunTerminalizedEvent(
                sessionId, parentRunId, "queued", null));
        logger.info("[LIFECYCLE] service=cp event=spawn_parent_woken runId={} sessionId={} toolCallId={}",
                parentRunId, sessionId, toolCallId);
    }
    private ChatRun findParentAwaiting(String childRunId, String toolCallId) {
        if (childJoins != null) {
            UUID projectedParent = childRunId != null
                    ? childJoins.parentForChild(childRunId).orElse(null)
                    : childJoins.parentForToolCall(toolCallId).orElse(null);
            if (projectedParent != null) {
                ChatRun parent = chatRuns.findById(projectedParent).orElse(null);
                if (parent != null && AWAITING_CHILD_STATUS.equals(parent.getStatus())) {
                    return parent;
                }
            }
        }
        List<ChatRun> suspended = chatRuns.findByStatus(AWAITING_CHILD_STATUS);
        for (ChatRun run : suspended) {
            if (childRunId != null && childRunId.equals(run.getAwaitingChildRunId())) {
                return run;
            }
            if (childRunId == null && toolCallId != null && toolCallId.equals(run.getAwaitingChildToolCallId())) {
                return run;
            }
        }
        return null;
    }
    private static boolean isTerminal(String status) {
        return ChatRunRepository.TERMINAL_STATUSES.contains(status);
    }
}
