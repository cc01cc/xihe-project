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

/**
 * task-1232 (D-1958) 路 B: the single wakeup entry for a parent Run suspended on a spawned child.
 *
 * <p>Why a narrow new service instead of extending {@code ChatRunTerminalService.settleWaitingLink}:
 * the terminal path already owns the child-side link clearing, and its 3-transaction ordering is
 * load-bearing (D-1934). A listener on the existing {@code ChatRunTerminalizedEvent} gives the same
 * wakeup with no change to the terminal choke point or the controller.</p>
 *
 * <p>Facts used, and why each is the only correct source:</p>
 * <ul>
 *   <li>The parent is found from {@code chat_runs.awaiting_child_run_id} — the parent-side mirror
 *       V191 added. {@code child.waiting_on_run_id} is already cleared by the terminal transaction
 *       before this event fires, so reading the child row cannot find the parent.</li>
 *   <li>{@code awaiting_child_tool_call_id} is carried along so the caller can prove the wakeup
 *       belongs to the same spawn_agent tool call (the Agent resumption keys on it).</li>
 *   <li>Status is re-checked here rather than trusted from the event: a Run that already left
 *       {@code awaiting_child} (cancel, timeout, or a second wakeup) must not be re-dispatched.</li>
 * </ul>
 *
 * <p>What this service deliberately does not do: it does not write a placeholder ToolMessage
 * (D-1958 B1/B2 keeps that in the Agent checkpoint), and it does not terminalize the parent. The
 * parent goes back to {@code queued}, which is the existing dispatchable vocabulary.</p>
 */
@Service
public class RunWakeupService {

    /** task-1232 (D-1958): the suspension status this service exists for. */
    public static final String AWAITING_CHILD_STATUS = "awaiting_child";

    private static final Logger logger = LoggerFactory.getLogger(RunWakeupService.class);

    private final ChatRunRepository chatRuns;
    private final ApplicationEventPublisher eventPublisher;
    /**
     * task-1880: optional so isolated unit constructions keep the historical two-argument seam.
     * Production always supplies it; without it the service falls back to the V191 scalar link.
     */
    @Autowired(required = false)
    private SpawnChildJoinProjection childJoins;

    /**
     * task-2279: the existing spawn/continuation queue is the dispatch handoff. Optional so the
     * historical two-argument unit seam still constructs; production always supplies it.
     */
    @Autowired(required = false)
    private RunDispatchQueue dispatchQueue;

    /** The wake CAS is native SQL; the cached parent entity must not shadow the committed status. */
    @Autowired(required = false)
    private EntityManager entityManager;

    public RunWakeupService(ChatRunRepository chatRuns, ApplicationEventPublisher eventPublisher) {
        this.chatRuns = chatRuns;
        this.eventPublisher = eventPublisher;
    }

    /** Result of one wakeup attempt; the recovery path needs the third answer, the event path does not. */
    public enum WakeOutcome {
        /** The parent was in {@code awaiting_child} and has been moved back to {@code queued}. */
        WOKEN,
        /** The parent is still suspended and its child has not reached a terminal state. */
        STILL_WAITING,
        /** Nothing to wake: no parent awaits this child, or the parent left the status already. */
        NO_WAKEUP
    }

    /**
     * Child terminal event → wake the parent suspended on it, if any.
     *
     * <p>Idempotent by construction: the second call finds the parent no longer in
     * {@code awaiting_child} and returns {@link WakeOutcome#NO_WAKEUP}.</p>
     */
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

    /** The wakeup entry keyed by the child run id (the parent-side mirror column). */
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

    /**
     * The wakeup entry keyed by the spawn tool call: only a parent whose recorded
     * {@code awaiting_child_tool_call_id} equals this tool call is eligible. Used when the caller
     * still holds the Agent-side tool call id (e.g. the resumed graph) and wants the wakeup bound to
     * that call rather than only to the child run id.
     */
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

    /**
     * Restart reconciliation (D-1958): {@code awaiting_child} is a live status, so a restart must not
     * terminalize the parent. If the child already ended while CP was down, wake now; if the child is
     * still running, leave the parent suspended; if the link itself is broken, report it so the caller
     * can settle it.
     */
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

    /** Moves a verified {@code awaiting_child} parent back to {@code queued} and announces it. */
    private WakeOutcome wake(ChatRun parent) {
        /*
         * task-1905: the durable projection owns the single-winner decision. Both child terminal
         * listeners run in independent REQUIRES_NEW transactions and can see "no live child" at
         * the same time. The UPDATE in claimLastChildWake is a database CAS on the parent row; only
         * the transaction that changes exactly one row may publish the queued event. This also
         * works across CP instances and after a restart because it does not rely on an in-memory
         * lock or a stale entity snapshot.
         */
        if (childJoins != null && childJoins.hasProjection(parent.getId())) {
            if (childJoins.hasLiveChildren(parent.getId())) {
                return WakeOutcome.STILL_WAITING;
            }
            List<SpawnJoinChildResult> childResults;
            try {
                childResults = childJoins.childResultsForParent(parent.getId());
            } catch (RuntimeException invalidJoin) {
                // Fail closed: never dispatch a parent with a malformed/unknown/duplicated child
                // result. The parent stays awaiting_child so an operator can repair the fact.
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
        /*
         * task-1880: serialise the final join decision on the parent row. Two child terminal
         * events can arrive together; both would otherwise observe "no live child" and publish
         * two wakeups. The lock also re-reads the status, so a replay after the first wake is a
         * strict no-op.
         */
        ChatRun locked = chatRuns.findByIdForUpdate(parent.getId()).orElse(null);
        if (locked == null || !AWAITING_CHILD_STATUS.equals(locked.getStatus())) {
            return WakeOutcome.NO_WAKEUP;
        }
        // A fan-out parent is not joinable while any projected child is still live. The scalar
        // anchor is only a compatibility view; it cannot decide the multi-child join.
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

    /**
     * Park only after the status transaction commits, then publish the queued event that drains
     * the queue. Publishing before parking would let the synchronous drain observe an empty queue.
     */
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
        // The existing terminal-event consumers (queue drain, wake fan-out) only need the session.
        eventPublisher.publishEvent(new com.cc01cc.p.xihe.cp.chat.ChatRunTerminalizedEvent(
                sessionId, parentRunId, "queued", null));
        logger.info("[LIFECYCLE] service=cp event=spawn_parent_woken runId={} sessionId={} toolCallId={}",
                parentRunId, sessionId, toolCallId);
    }

    /**
     * Scans the suspended parents. {@code awaiting_child} is a rare status, so this is an in-memory
     * filter over {@code findByStatus} rather than a new repository query — the repository is outside
     * this card's write scope, and one fact stays in one place.
     */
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
