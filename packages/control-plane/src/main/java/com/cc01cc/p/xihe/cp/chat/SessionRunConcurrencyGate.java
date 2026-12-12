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

/**
 * The single owner of "how many ChatRuns may one Session have
 * in flight".
 *
 * <p>The authoritative check is this count, evaluated <b>while the caller already holds the
 * Session row lock</b> ({@code findByIdForUpdate}), inside the same transaction that inserts the
 * run. That is what makes it atomic across requests and instances without adding a DB constraint —
 * SQL cannot express "at most N rows in non-terminal status" with a unique index. The JVM map in
 * {@link ChatActiveRunRegistry} can express neither "up to N" nor multi-instance, so it only
 * answers "which runs is this process driving?" and never gates admission.</p>
 *
 * <p>The admission count does not count <b>waiting-for-human</b> Runs. A Run blocked on a pending
 * user question or a live approval holds no execution slot, so "two agents asked simultaneously,
 * the third message 409s" cannot happen. Every non-terminal Run is exactly one of <em>waiting</em>
 * (human input pending), <em>parked</em> (queued for resume, see {@link RunDispatchQueue}), or
 * <em>executing</em>; admission requires {@code executing + parked < cap} — parked entries double
 * as virtual slots, so "no jumping the queue" falls out of the count instead of needing a separate
 * rule.</p>
 *
 * <p>The cap is {@code agent-config.maxConcurrentRunsPerSession} (instance-only,
 * default 2, range 1–4). {@code cap=1} reproduces single-flight behaviour, so tightening the
 * valve is one config write and not a code switch. Unreadable/invalid values fall back to the
 * default with a warning: this is a resource-admission valve, not a security boundary, so a
 * misconfigured value must not fail every chat. The cap NUMBER is user-owned — this class
 * never changes it.</p>
 *
 * <p>Snapshot honesty: the waiting probe reads
 * {@code user_questions}/{@code approval_requests}, whose writers do not take the
 * Session row lock, so the classification is a point-in-time snapshot. That is
 * sufficient: the hard bound {@code executing ≤ cap} is enforced structurally by
 * the resume gate ({@link #canResume}) plus the drain, not by this admission
 * snapshot.</p>
 *
 * <p>A Run suspended on a spawned child ({@code awaiting_child}) is a
 * <b>spawn join</b>, not a human wait — it owns its slot. The child owns one too, so freeing
 * the parent's slot would let one spawn consume two slots for the price of one.</p>
 */
@Component
public class SessionRunConcurrencyGate {

    static final int DEFAULT_MAX_CONCURRENT_RUNS = 2;
    static final int MAX_CONCURRENT_RUNS_CEILING = 4;
    static final String CONFIG_DOMAIN = "agent-config";
    static final String CONFIG_KEY = "maxConcurrentRunsPerSession";

    /**
     * Live human-interaction states on the approval side; identical to
     * {@code UserQuestionService.APPROVAL_LIVE_STATES} (kept private there), so a
     * run with any of these owns — and is blocked by — a human slot.
     */
    private static final List<String> APPROVAL_LIVE_STATES =
            List.of("pending", "dispatching", "dispatch_unknown");

    /** Spawn join — a non-terminal status that deliberately owns a slot. */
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

    /** Configured cap; invalid or unreadable values fall back to the default. */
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

    /**
     * Waiting-for-human: the run is blocked on a human answer, so it occupies no
     * admission slot. Definition (evidence §7.1): {@code awaiting_approval} status,
     * or a pending user question, or a live approval request. A parked run is never
     * waiting: its human interaction was already answered/decided.
     */
    private boolean isWaiting(ChatRun run) {
        if (AWAITING_CHILD_STATUS.equals(run.getStatus())) {
            // A spawn join is not a human wait — it owns a slot (see class doc).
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

    /**
     * Admission occupancy {@code E + Q}: every non-terminal Run that is not
     * waiting — executing and parked alike. Parked entries count as virtual slots
     * so a queued resume cannot be jumped by a fresh admission.
     * This is the number the admission gate compares against the cap.
     */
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

    /**
     * Executing count {@code E}: occupancy minus parked entries. A parked run holds
     * a virtual admission slot but is not executing, so drains compare this number
     * against the cap before resuming the queue head.
     */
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

    /**
     * Resume gate: true when this Run may resume executing now, i.e.
     * the executing count of the Session <b>excluding this Run</b> is below the cap.
     * The resuming Run itself may transiently classify as executing (after its
     * answer CAS it is no longer waiting), so it is excluded from the count. Parked
     * entries never count here — they are not executing.
     */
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

    /**
     * Admission gate. Callers MUST already hold the Session row lock (both
     * {@code ChatSubmissionService.persist} and
     * {@code ChatRunContinuationService.continueRun} do), otherwise the count is
     * only advisory. {@code public} only because {@code chat.submit.SubmissionAdmission} owns this
     * check; behaviour, wording and the 409 code are part of the contract.
     *
     * @throws CpApiException {@code 409 CHAT_IN_PROGRESS} when the Session already
     *                        holds {@code cap} non-waiting Runs (executing or
     *                        parked — parked ones block admission so the queue
     *                        cannot be jumped).
     */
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

    /** True when the Session has room for one more in-flight Run. */
    boolean hasSlot(String sessionId) {
        return admissionOccupancy(sessionId) < maxConcurrentRuns();
    }

    /**
     * spawn 准入门。
     * 调用方必须已持 parent Run 行锁（{@link ChatRunRepository#findByIdForUpdate}）——与 cancel 的
     * 条件更新在同一行序列化：cancel 先认领则此处拒绝，spawn 先提交则 cancel 的传播看到已提交 child。
     * 只放行在途且未被认领的状态；幂等 replay 在本门之前返回。
     */
    static void requireActiveParentRunForSpawn(ChatRun parentRun) {
        if (!ChatRunRepository.ACTIVE_LEASE_STATUSES.contains(parentRun.getStatus())) {
            throw new CpApiException(HttpStatus.CONFLICT, "SPAWN_PARENT_RUN_NOT_ACTIVE",
                    "Parent run no longer accepts spawn: " + parentRun.getStatus());
        }
    }

}
