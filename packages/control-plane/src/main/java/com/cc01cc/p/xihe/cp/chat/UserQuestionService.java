package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.entity.ChatRun;
import com.cc01cc.p.xihe.cp.entity.Session;
import com.cc01cc.p.xihe.cp.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.entity.UserQuestion;
import com.cc01cc.p.xihe.cp.event.TriggerEventPublisher;
import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import com.cc01cc.p.xihe.cp.policy.PolicyRequest;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.policy.ToolShape;
import com.cc01cc.p.xihe.cp.repository.ChatApprovalRepository;
import com.cc01cc.p.xihe.cp.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.repository.UserQuestionRepository;
import com.cc01cc.p.xihe.cp.service.SessionReadAccess;
import com.cc01cc.p.xihe.cp.trigger.DecisionGuardGrantReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * PLAN-0660 M5-B / T5.9: the question state machine ("the agent is waiting for an answer").
 *
 * <p>Frozen contract: PLAN-0648 design.md §5.2/§6 (merged by D66-12) and
 * {@code spec/session/user-channel.md} §5/§6. CP owns the durable state; the Agent owns the wait
 * deadline. States move forward only: {@code pending -> answered} (the addressee, CAS),
 * {@code pending -> expired} (deadline, or the run reached a terminal status),
 * {@code pending -> cancelled} (the run was cancelled).</p>
 *
 * <p><b>Deadline settlement is lazy (V13 / PLAN-0660).</b> CP owns no scheduler for
 * {@code user_questions} and the Agent's timeout callback is not part of this layer, so the deadline
 * becomes durable at the first read of the row: the list projection, the {@code pendingCount} and
 * the single-read faces settle every overdue {@code pending} row to {@code expired} before they
 * answer. A user therefore stops seeing an answerable card at the deadline instead of only learning
 * it from a 409 after clicking. The state machine stays the only writer of terminal states — this is
 * the same conditional {@code pending -> expired} settle that already existed on the late-answer
 * path, merely triggered earlier; a late answer still reports {@code 409 QUESTION_EXPIRED} even
 * though a previous read already persisted the expiry.</p>
 *
 * <h2>Lock order (deliberate, read before changing anything here)</h2>
 *
 * <p>The project's frozen run-level order is <b>Session → Run</b>
 * ({@code ChatRunTerminalService:353}, {@code ChatSubmissionService:769-773},
 * {@code ChatRunCancellationService:180-186}). {@link #recordPending} takes the <b>Run</b> lock only
 * — the second lock of that pair, never Run→Session — which is the same single-lock shape as
 * {@code ChatRunTransportService:59}. It never touches the identity write protocol
 * ({@code instance_owner → role → principal}, D-175/D-180): those locks guard user/role
 * materialisation, this one serialises human-interaction creation <i>for one run</i>.</p>
 *
 * <p>Why a lock is required at all: "one pending human interaction per run" spans
 * {@code approval_requests} and {@code user_questions}, so no database constraint can express it
 * (V128 header; PLAN-0648 §6). The approval write path today
 * ({@code ApprovalService.recordPending}:150) reads the run with an <b>unlocked</b> {@code findById}
 * and takes no run lock, so a check-then-act between the two tables has no serialisation point. The
 * run row is that point: holding it makes the two-table check atomic against every other question
 * creation, and against any future approval claim that follows the same order. If an approval write
 * path ever needs the run lock too, it must take it <b>before</b> touching {@code approval_requests}
 * — same order, no inversion.</p>
 *
 * <p>Check-then-act is therefore allowed <i>inside</i> the locked section only; an unlocked
 * check-then-act over these two tables is exactly the race this design removes.</p>
 *
 * <h2>Minimisation (hard rule)</h2>
 *
 * <p>Question and answer bodies are untrusted text: they never appear in a log line, an audit detail,
 * a problem detail or an SSE payload — only {@code questionId}, the state and the length. The audit
 * row is written for the <b>answer</b> only: {@code audit_logs.user_id} is the acting human, and the
 * creation of a question is agent-initiated (the same reason the approval relay records domain
 * history instead of an audit row).</p>
 */
@Service
public class UserQuestionService {

    private static final Logger logger = LoggerFactory.getLogger(UserQuestionService.class);

    /** PLAN-0648 §6: the write-side prompt limit; a writer rule, deliberately not a DB CHECK. */
    public static final int MAX_PROMPT_LENGTH = 2000;

    /**
     * Lead ruling ⑧-2 (2026-11-05): the answer limit is symmetric with the prompt limit. Same shape as
     * {@link #MAX_PROMPT_LENGTH} — a writer rule, not a DB CHECK, so V128's frozen schema is untouched.
     */
    public static final int MAX_ANSWER_LENGTH = 2000;

    /** Default and maximum window of one projection page (the route supplies {@code limit}). */
    private static final int DEFAULT_PROJECTION_LIMIT = 20;
    private static final int MAX_PROJECTION_LIMIT = 100;

    /** Live human-interaction states on the approval side: any of them owns the run's human slot. */
    private static final List<String> APPROVAL_LIVE_STATES =
            List.of("pending", "dispatching", "dispatch_unknown");

    /** The only two settle targets; {@code answered} is reachable only through {@link #answer}. */
    private static final List<String> SETTLE_TARGETS =
            List.of(UserQuestion.STATE_EXPIRED, UserQuestion.STATE_CANCELLED);

    private static final List<String> KNOWN_STATES = List.of(UserQuestion.STATE_PENDING,
            UserQuestion.STATE_ANSWERED, UserQuestion.STATE_EXPIRED, UserQuestion.STATE_CANCELLED);

    /** Terminal ChatRun statuses that mean "the user cancelled" rather than "it finished". */
    private static final List<String> RUN_CANCELLED_STATUSES =
            List.of("cancelled", "cancelling");

    private final UserQuestionRepository questions;
    private final ChatRunRepository runs;
    private final ChatApprovalRepository approvals;
    private final SessionRepository sessions;
    private final UserQuestionAgentClient agentClient;
    private final SessionReadAccess sessionReadAccess;
    private final AuditLogger audit;
    private final TransactionTemplate transactionTemplate;
    private final ChatRunDispatchQueueService dispatchQueueService;
    /**
     * task-1913: the question is the second subject the decision guard may answer on behalf. The
     * durable event is published in the same transaction that inserts the question row, exactly
     * as approvals do; a missing publisher (mocked unit lane) is fail-closed for triggers only,
     * never for the question itself.
     */
    private TriggerEventPublisher triggerEvents;
    @Autowired(required = false)
    public void setTriggerEvents(TriggerEventPublisher triggerEvents) {
        this.triggerEvents = triggerEvents;
    }
    /**
     * task-1880: the caller-provenance half of the ask gate. Null in the mocked unit lanes, where
     * the addressee/session checks alone apply (fail closed, never widen) — the same seam pattern the
     * {@code requesterAuthority} field uses.
     */
    @Autowired(required = false)
    private SessionParticipantRepository participantRepository;
    /**
     * task-859: the approval authority is {@code (action:approve, this request's resource)}, not
     * "is the caller the run owner". Null in the clock-seam constructor used by unit tests, where
     * the addressee rule alone applies (fail closed, never widen).
     */
    private final RequesterAuthority requesterAuthority;
    /**
     * BL-423: the deadline is a wall-clock boundary, so "which side of {@code expiresAt} are we on"
     * has to be answerable <b>once per request</b> and pin-able in tests. Same seam pattern as
     * {@code LoginAttemptService}/{@code ResourceGovernor}.
     */
    private final Clock clock;

    /**
     * task-1913: the explicit {@code DECIDE_ON_BEHALF} grant reader for the on-behalf answer
     * path. Null in the mocked unit lanes, where the addressee rule alone applies (fail closed,
     * never widen) — the same seam pattern as {@code requesterAuthority}.
     */
    private DecisionGuardGrantReader decisionGuardGrants;

    /** task-1913: Spring wiring of the grant reader; unused in the clock/test constructors. */
    @Autowired(required = false)
    public void setDecisionGuardGrants(DecisionGuardGrantReader decisionGuardGrants) {
        this.decisionGuardGrants = decisionGuardGrants;
    }

    /**
     * Spring's entry point. The {@code @Autowired} is required because the clock seam below adds a
     * second constructor: with more than one candidate, Spring falls back to "no-arg or explicit
     * annotation" and a class with two plain constructors fails to instantiate. Same shape as
     * {@code LoginAttemptService}.
     */
    @Autowired
    public UserQuestionService(UserQuestionRepository questions, ChatRunRepository runs,
            ChatApprovalRepository approvals, SessionRepository sessions,
            UserQuestionAgentClient agentClient, SessionReadAccess sessionReadAccess, AuditLogger audit,
            PlatformTransactionManager transactionManager,
            ChatRunDispatchQueueService dispatchQueueService,
            RequesterAuthority requesterAuthority) {
        this(questions, runs, approvals, sessions, agentClient, sessionReadAccess, audit,
                transactionManager, Clock.systemUTC(), dispatchQueueService, requesterAuthority);
    }

    UserQuestionService(UserQuestionRepository questions, ChatRunRepository runs,
            ChatApprovalRepository approvals, SessionRepository sessions,
            UserQuestionAgentClient agentClient, SessionReadAccess sessionReadAccess, AuditLogger audit,
            PlatformTransactionManager transactionManager, Clock clock,
            ChatRunDispatchQueueService dispatchQueueService) {
        this(questions, runs, approvals, sessions, agentClient, sessionReadAccess, audit,
                transactionManager, clock, dispatchQueueService, null);
    }

    /**
     * Test-seam overload retained only so the task-837 test tree keeps compiling while that card
     * owns the assertions. With no requester authority the addressee rule alone applies (fail
     * closed, never widen).
     *
     * @deprecated task-837 removes this once the tests construct the production shape.
     */
    @Deprecated(forRemoval = true)
    UserQuestionService(UserQuestionRepository questions, ChatRunRepository runs,
            ChatApprovalRepository approvals, SessionRepository sessions,
            UserQuestionAgentClient agentClient, SessionReadAccess sessionReadAccess, AuditLogger audit,
            PlatformTransactionManager transactionManager,
            ChatRunDispatchQueueService dispatchQueueService) {
        this(questions, runs, approvals, sessions, agentClient, sessionReadAccess, audit,
                transactionManager, Clock.systemUTC(), dispatchQueueService, null);
    }

    UserQuestionService(UserQuestionRepository questions, ChatRunRepository runs,
            ChatApprovalRepository approvals, SessionRepository sessions,
            UserQuestionAgentClient agentClient, SessionReadAccess sessionReadAccess, AuditLogger audit,
            PlatformTransactionManager transactionManager, Clock clock,
            ChatRunDispatchQueueService dispatchQueueService,
            RequesterAuthority requesterAuthority) {
        this.questions = questions;
        this.runs = runs;
        this.approvals = approvals;
        this.sessions = sessions;
        this.agentClient = agentClient;
        this.sessionReadAccess = sessionReadAccess;
        this.audit = audit;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.clock = clock;
        this.dispatchQueueService = dispatchQueueService;
        this.requesterAuthority = requesterAuthority;
    }

    /** Single source of "now" for this request; never call {@link Instant#now()} in this class. */
    private Instant now() {
        return clock.instant();
    }

    // ---------------------------------------------------------------------------------------
    // creation: recordPending
    // ---------------------------------------------------------------------------------------

    /**
     * Persists the question the Agent relayed and hands back the durable row.
     *
     * <p>Ownership validation mirrors {@code ApprovalService.recordPending}: the event must name the
     * active run, its session, its user and its workspace, otherwise the relay is refused with the
     * same {@code AGENT_EVENT_ID_MISMATCH} shape. Difficulty of any kind (blank/oversize prompt,
     * missing run) fails closed before a row exists.</p>
     *
     * @param expiresAt the {@code askTimed} deadline; {@code null} for a blocking {@code ask}
     * @param askedByParticipantId the asking agent participant, or {@code null} when the caller has none
     */
    @Transactional
    public UserQuestion recordPending(String expectedSessionId, String expectedRunId, String userId,
            String workspaceId, String prompt, Instant expiresAt, UUID askedByParticipantId) {
        String body = requirePrompt(prompt);
        UUID runId = parseRunId(expectedRunId);
        // Lock order: Run only (second lock of the frozen Session → Run pair). See the class javadoc.
        ChatRun run = runs.findByIdForUpdate(runId).orElseThrow(() -> new CpApiException(
                HttpStatus.BAD_GATEWAY, "AGENT_EVENT_ID_MISMATCH",
                "User question references an unknown chat run"));
        requireRunOwnership(run, expectedSessionId, expectedRunId, userId, workspaceId);
        // task-1880: a child run is no longer refused just for having a parent_run_id. The gate is
        // "the Session has a human interaction surface AND this caller may ask on its run" — a
        // spawned sub-session is a first-class conversation, so its agent may ask its own human.
        requireQuestionSurface(run, askedByParticipantId);
        // Both tables are read while the run row is locked, so this pair of checks is atomic.
        if (!approvals.findByRunIdAndStateIn(expectedRunId, APPROVAL_LIVE_STATES).isEmpty()) {
            logger.info("[LIFECYCLE] service=cp event=run_question_refused runId={} reason=approval_pending",
                    expectedRunId);
            throw new CpApiException(HttpStatus.CONFLICT, "QUESTION_APPROVAL_PENDING",
                    "A pending approval already owns this run's human interaction");
        }
        if (questions.existsByRunIdAndState(runId, UserQuestion.STATE_PENDING)) {
            logger.info("[LIFECYCLE] service=cp event=run_question_refused runId={} reason=question_pending",
                    expectedRunId);
            throw new CpApiException(HttpStatus.CONFLICT, "QUESTION_ALREADY_PENDING",
                    "This run is already waiting for an answer");
        }
        // v1 addressee is the run owner (PLAN-0648 decision #14: the session owner is the only
        // human a root run may ask). Cross-user asking needs a wider session-visibility decision.
        UserQuestion row = new UserQuestion(UUID.fromString(run.getSessionId()), runId,
                askedByParticipantId, UUID.fromString(run.getUserId()), body, expiresAt);
        UserQuestion saved = questions.save(row);
        publishUserQuestionAsked(saved, run);
        // Body excluded on purpose: only the id and the length may leave CP (spec §5.2).
        logger.info("[LIFECYCLE] service=cp event=run_question_asked questionId={} sessionId={}"
                        + " runId={} promptLength={}", saved.getId(), run.getSessionId(),
                expectedRunId, body.length());
        return saved;
    }

    /**
     * task-1913: the durable "the Agent is waiting for an answer" fact is also the trigger fact.
     * The payload names only server-derived identities (question, run, session, addressee) and
     * the action class; the prompt never enters the trigger table, matching the approval payload
     * shape and the user-channel minimisation rule.
     */
    private void publishUserQuestionAsked(UserQuestion question, ChatRun run) {
        if (triggerEvents == null) {
            return;
        }
        UUID workspaceId;
        try {
            workspaceId = UUID.fromString(run.getWorkspaceId());
        } catch (RuntimeException invalid) {
            return;
        }
        TriggerTypes.ActorKind actorKind = run.getAgentPrincipalId() == null
                ? TriggerTypes.ActorKind.USER : TriggerTypes.ActorKind.AGENT;
        String actorId = run.getAgentPrincipalId() == null
                ? run.getUserId() : run.getAgentPrincipalId().toString();
        var payload = com.cc01cc.p.xihe.cp.event.TriggerJson.objectNode(null);
        payload.put("questionId", question.getId().toString());
        payload.put("runId", run.getId().toString());
        payload.put("sessionId", run.getSessionId());
        payload.put("onBehalfOfUserId", question.getAddresseeUserId().toString());
        payload.put("subjectUserId", question.getAddresseeUserId().toString());
        payload.put("actionClass", "write");
        payload.put("tool", "user_question");
        triggerEvents.publish(new TriggerRecords.EventDraft(
                "user.question.asked:" + question.getId(),
                TriggerTypes.EventType.USER_QUESTION_ASKED,
                workspaceId,
                TriggerTypes.SourceKind.USER_QUESTION,
                question.getId().toString(),
                actorKind,
                actorId,
                "user_question",
                question.getId().toString(),
                null,
                TriggerTypes.Visibility.OWNER,
                now(),
                payload,
                run.getId().toString(),
                null,
                null,
                0));
    }

    /**
     * task-1880: the ask gate. Root and child runs use the SAME rule:
     * <ul>
     *   <li>the run's Session must exist, be readable by the addressee (the human who owns the
     *       session), which is the interaction surface;</li>
     *   <li>when the relay names the asking participant, that row must belong to this Session, be
     *       enabled, be an AGENT, and carry the run's responder principal — otherwise the relay is
     *       provenance-broken and is refused with the existing mismatch shape.</li>
     * </ul>
     * Both halves need the participant repository to distinguish "caller may not ask" from
     * "session missing"; when it is absent (mocked unit lanes, no Spring wiring) the pre-task-1880
     * addressee rule alone applies, which never widens access. Production always injects it.
     */
    private void requireQuestionSurface(ChatRun run, UUID askedByParticipantId) {
        if (participantRepository == null) {
            // Mocked unit lane (no Spring wiring): the addressee/session checks alone apply, the
            // same fail-closed seam shape as {@code requesterAuthority}. Production always injects it.
            return;
        }
        Session session;
        try {
            session = sessions.findById(UUID.fromString(run.getSessionId())).orElse(null);
        } catch (RuntimeException invalid) {
            session = null;
        }
        if (session == null || session.isArchived()) {
            logger.info("[LIFECYCLE] service=cp event=run_question_refused runId={} reason=session_unavailable",
                    run.getId());
            throw new CpApiException(HttpStatus.CONFLICT, "QUESTION_SURFACE_UNAVAILABLE",
                    "The run's Session is missing or archived; no human interaction surface exists");
        }
        if (askedByParticipantId != null) {
            SessionParticipant participant = participantRepository
                    .findByIdAndSessionId(askedByParticipantId, session.getId()).orElse(null);
            boolean matchesRun = participant != null
                    && participant.getDisabledAt() == null
                    && SessionParticipant.KIND_AGENT.equals(participant.getPrincipalKind())
                    && run.getAgentPrincipalId() != null
                    && run.getAgentPrincipalId().toString()
                            .equals(participant.getPrincipalId().toString());
            if (!matchesRun) {
                logger.info("[LIFECYCLE] service=cp event=run_question_refused runId={} reason=caller_mismatch",
                        run.getId());
                throw new CpApiException(HttpStatus.BAD_GATEWAY, "AGENT_EVENT_ID_MISMATCH",
                        "The asking participant does not belong to this run's responder");
            }
        }
        boolean readable;
        try {
            readable = sessionReadAccess
                    .resolve(run.getUserId(), run.getWorkspaceId(), run.getSessionId())
                    .access().readAllowed();
        } catch (CpApiException notVisible) {
            readable = false;
        }
        if (!readable) {
            logger.info("[LIFECYCLE] service=cp event=run_question_refused runId={} reason=no_human_surface",
                    run.getId());
            throw new CpApiException(HttpStatus.CONFLICT, "QUESTION_SURFACE_UNAVAILABLE",
                    "The human addressee cannot read this run's Session");
        }
    }

    // ---------------------------------------------------------------------------------------
    // the user's answer: one conditional statement decides
    // ---------------------------------------------------------------------------------------

    /**
     * Answers a pending question. Only the addressee may answer; everybody else — including a session
     * reader who can see the question — gets the same 404 as for a nonexistent id, so the endpoint
     * never leaks existence (spec §5.3, T5.10).
     *
     * <p>The CAS carries the deadline predicate, so "expired at the same moment as the answer" can
     * never be recorded as answered. When the CAS loses, the row is re-read (fresh state, bypassing
     * the persistence context) and the caller gets the honest conflict: {@code 409
     * QUESTION_ALREADY_SETTLED} when somebody else settled it, {@code 409 QUESTION_EXPIRED} when the
     * deadline passed (that row is settled to {@code expired} on the way out — lazy settlement, the
     * same shape as the approval expiry path).</p>
     *
     * <p>Ordering (T5.12, claim-then-dispatch with a rollback, mirroring {@code ApprovalService}'s
     * claim-before-deliver shape): the CAS advance and the callback to the waiting Agent happen
     * inside <b>one</b> transaction, so a delivery that the Agent did not accept rolls the advance
     * back and the row stays {@code pending}. Only a 2xx from the Agent makes an answer durable — a
     * failed callback must never fabricate {@code answered}. The answer body travels on that internal
     * call (that is its purpose) but never into a log/audit/problem detail.</p>
     *
     * <p>The losing-CAS path deliberately sits <b>outside</b> that transaction: the lazy expiry there
     * must survive the thrown 409 (inside a transaction it would be rolled back and leave a pending
     * row nobody can answer — the exact bug the PostgreSQL lane caught in T5.9). Same reason the
     * method itself is not {@code @Transactional}: with {@code TransactionTemplate} the transactional
     * scope is explicit at any call site (precedent: {@code ChatRunCancellationService:76},
     * {@code AuthController:121}), and it cannot accidentally cover the 409 branch.</p>
     *
     * <p>Visibility is checked <b>before</b> the body is validated: a non-addressee gets the uniform
     * 404 even when the payload is blank or malformed. Answering a stranger's question can therefore
     * never be used as a body-validation oracle ("400 vs 404"), which is what "same 404, no 403
     * branch" means for this route.</p>
     */
    public UserQuestion answer(UUID questionId, String userId, String answer) {
        UUID addressee = parseUserId(userId);
        Instant now = clock.instant();
        UserQuestion delivered = transactionTemplate.execute(status -> deliverAnswer(
                questionId, userId, addressee, answer, now));
        if (delivered != null) {
            return delivered;
        }
        // CAS lost. findStateById is a scalar projection, so it sees the committed state even though
        // an earlier read of the same row may still be cached in the persistence context.
        String state = questions.findStateById(questionId).orElse(null);
        if (state == null) {
            throw notFound();
        }
        if (!UserQuestion.STATE_PENDING.equals(state)) {
            // A read may already have settled this row lazily (list / badge / single read). Keep the
            // frozen deadline vocabulary: when the deadline is what made it terminal, this is
            // QUESTION_EXPIRED, not a generic "already settled".
            if (UserQuestion.STATE_EXPIRED.equals(state) && deadlinePassed(questionId, now)) {
                throw new CpApiException(HttpStatus.CONFLICT, "QUESTION_EXPIRED",
                        "This question has expired");
            }
            throw new CpApiException(HttpStatus.CONFLICT, "QUESTION_ALREADY_SETTLED",
                    "This question was already settled");
        }
        // Still pending ⇒ the only predicate that can have failed is the deadline.
        questions.settlePending(questionId, UserQuestion.STATE_EXPIRED, now());
        logger.info("[LIFECYCLE] service=cp event=run_question_expired questionId={}"
                + " reason=answer_after_deadline", questionId);
        throw new CpApiException(HttpStatus.CONFLICT, "QUESTION_EXPIRED",
                "This question has expired");
    }

    /**
     * task-1913: answers a pending question on behalf of its addressee.
     *
     * <p>This is the ONLY delegated answer path, and it is strictly narrower than {@link
     * #answer}: the caller must act for the question's own addressee, that user must own an
     * explicit enabled {@code DECIDE_ON_BEHALF} grant for the guard principal, and the row must
     * still be pending. The normal addressee answer path and its semantics are untouched.</p>
     *
     * <p>The audit row keeps the acting principal as {@code userId} and records {@code
     * on_behalf_of_user_id} separately (V264), so "the guard answered" and "for whom" are both
     * durable facts. Delegated answers to other users' questions are refused with the same
     * uniform 404 as a missing row.</p>
     *
     * @param questionId    the pending question
     * @param guardPrincipalId the acting guard principal
     * @param onBehalfOfUserId the represented user; must equal the question's addressee
     * @param answer        the answer body
     * @param workspaceId   the workspace the event named (must match the run's workspace)
     */
    @Transactional
    public UserQuestion answerOnBehalf(UUID questionId, String guardPrincipalId,
            String onBehalfOfUserId, String answer, String workspaceId) {
        UUID guardPrincipal = parseUserId(guardPrincipalId);
        UUID represented = parseUserId(onBehalfOfUserId);
        UserQuestion row = questions.findById(questionId).orElseThrow(UserQuestionService::notFound);
        if (!represented.equals(row.getAddresseeUserId())) {
            throw notFound();
        }
        if (!hasDecisionGrant(guardPrincipal, represented, workspaceId)) {
            throw notFound();
        }
        String body = requireAnswer(answer);
        Instant now = clock.instant();
        if (questions.markAnswered(questionId, body, now) != 1) {
            throw new CpApiException(HttpStatus.CONFLICT, "QUESTION_ALREADY_SETTLED",
                    "This question was already settled");
        }
        boolean resumed = dispatchQueueService.resumeQuestionOrPark(row, body);
        row.setState(UserQuestion.STATE_ANSWERED);
        row.setAnswer(body);
        row.setSettledAt(now);
        audit.recordDurableChange(guardPrincipal.toString(), null, "user_question_answered",
                "user_question", questionId.toString(), auditDetail(row, body.length()),
                represented);
        logger.info("[LIFECYCLE] service=cp event=run_question_answered_on_behalf questionId={}"
                        + " sessionId={} runId={} answerLength={} resumed={}",
                questionId, row.getSessionId(), row.getRunId(), body.length(), resumed);
        return row;
    }

    /**
     * True when this guard holds an explicit, enabled {@code DECIDE_ON_BEHALF} grant for the
     * represented user in this workspace. A missing reader (mocked unit lanes) fails closed.
     */
    private boolean hasDecisionGrant(UUID guardPrincipal, UUID represented, String workspaceId) {
        if (decisionGuardGrants == null || workspaceId == null || workspaceId.isBlank()) {
            return false;
        }
        try {
            return decisionGuardGrants
                    .grantFor(guardPrincipal, TriggerTypes.EventType.USER_QUESTION_ASKED,
                            UUID.fromString(workspaceId), represented)
                    .isPresent();
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    /** True when the row's {@code expires_at} is at or before {@code at} (the answer CAS predicate). */
    private boolean deadlinePassed(UUID questionId, Instant at) {
        return questions.findById(questionId)
                .map(row -> row.getExpiresAt() != null && !row.getExpiresAt().isAfter(at))
                .orElse(false);
    }

    /**
     * The transactional half of {@link #answer}: advance, deliver, audit.
     *
     * @return the answered row, or {@code null} when the CAS lost (nothing was written, so nothing to
     *         roll back and the caller owns the 409 vocabulary)
     */
    private UserQuestion deliverAnswer(UUID questionId, String userId, UUID addressee, String rawAnswer,
            Instant now) {
        UserQuestion row = questions.findById(questionId).orElseThrow(UserQuestionService::notFound);
        // task-859: the addressee is the primary answerer, and approval authority is the atom
        // (action:approve, this request's resource). Ownership alone is no longer the only gate —
        // but it stays sufficient, because the default USER preset does not hold action:approve and
        // the human a run asks must always be able to answer their own agent.
        if (!addressee.equals(row.getAddresseeUserId()) && !holdsApproveAuthority(row, userId)) {
            // 404, never 403: "not authorised" and "does not exist" must be indistinguishable here —
            // and this check runs before any body validation, so a stranger never sees a 400.
            throw notFound();
        }
        // Only the addressee reaches this point, so a blank/absent body is now honestly a validation
        // error about *this* caller's request (400), not an existence oracle.
        String body = requireAnswer(rawAnswer);
        if (questions.markAnswered(questionId, body, now) != 1) {
            return null;
        }
        // Fail-closed: if this call throws, the transaction rolls the advance back and the question
        // stays pending for another attempt. task-161 / D-1786 面 B：唤醒前先申请执行槽 ——
        // 拿到槽 → 立即 respond（本路径，行为同原样）；拿不到 → park（答案保持 durable，
        // respond 挂到 ChatRunTerminalizedEvent 排水，run 落 'queued' 作事实标记）。
        boolean resumed = dispatchQueueService.resumeQuestionOrPark(row, body);
        row.setState(UserQuestion.STATE_ANSWERED);
        row.setAnswer(body);
        row.setSettledAt(now);
        audit.recordDurableChange(userId, null, "user_question_answered", "user_question",
                questionId.toString(), auditDetail(row, body.length()));
        logger.info("[LIFECYCLE] service=cp event=run_question_answered questionId={}"
                        + " sessionId={} runId={} answerLength={} resumed={}",
                questionId, row.getSessionId(), row.getRunId(), body.length(), resumed);
        return row;
    }

    /**
     * task-859: true when {@code userId} holds {@code (action:approve, this request's resource)} in
     * the run's workspace. The resource names the request itself (session + run); the approve grant
     * carries the {@code $request} sentinel, so it covers exactly the resource being decided and
     * never a wildcard. Failure to resolve the scope fails closed.
     */
    private boolean holdsApproveAuthority(UserQuestion row, String userId) {
        if (requesterAuthority == null || userId == null || row.getRunId() == null) {
            return false;
        }
        try {
            ChatRun run = runs.findById(row.getRunId()).orElse(null);
            if (run == null || run.getWorkspaceId() == null) {
                return false;
            }
            String resource = "session:" + row.getSessionId() + "/run:" + row.getRunId();
            return requesterAuthority.allowsForUser(new PolicyRequest(
                    "approval.decide",
                    List.of(ToolFaceRegistry.ACTION_APPROVE),
                    List.of(resource),
                    ToolShape.OPAQUE,
                    userId,
                    run.getWorkspaceId(),
                    null, null, null), UUID.fromString(run.getWorkspaceId()));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    // ---------------------------------------------------------------------------------------
    // terminal settle: expired / cancelled
    // ---------------------------------------------------------------------------------------

    /**
     * Settles one pending question as {@code expired} or {@code cancelled}.
     *
     * <p>Idempotent by construction: the update only matches {@code state = 'pending'}, so a repeated
     * call returns 0 and can never overwrite an {@code answered} row (the "terminal states never roll
     * back" invariant).</p>
     *
     * @return 1 when a pending row moved, 0 when there was nothing left to settle
     */
    @Transactional
    public int settle(UUID questionId, String targetState) {
        if (!SETTLE_TARGETS.contains(targetState)) {
            throw new IllegalArgumentException("settle target must be expired or cancelled: " + targetState);
        }
        int changed = questions.settlePending(questionId, targetState, now());
        if (changed > 0) {
            logSettled(targetState, "questionId=" + questionId, 1);
        }
        return changed;
    }

    /**
     * Run-scoped cleanup for the terminal path: a run that finished leaves no question waiting, and a
     * run that was cancelled turns its pending questions into {@code cancelled} (design: terminal run
     * ⇒ expired, explicit cancellation ⇒ cancelled).
     *
     * <p>Pending rows only, so re-entry from a replay or a duplicate settle is a no-op.</p>
     *
     * @return the number of rows that actually moved
     */
    @Transactional
    public int cancelPendingForTerminalRun(UUID runId, String terminalStatus) {
        if (runId == null) {
            return 0;
        }
        String target = RUN_CANCELLED_STATUSES.contains(terminalStatus)
                ? UserQuestion.STATE_CANCELLED
                : UserQuestion.STATE_EXPIRED;
        int changed = questions.settlePendingForRun(runId, target, now());
        if (changed > 0) {
            logSettled(target, "runId=" + runId + " terminalStatus=" + terminalStatus, changed);
        }
        return changed;
    }

    // ---------------------------------------------------------------------------------------
    // read faces
    // ---------------------------------------------------------------------------------------

    /**
     * The projection for one addressee: {@code state='pending'} by default, newest first, bounded.
     * The paired count is {@link #pendingCount} — it is derived from rows, never stored.
     *
     * <p>Reading settles overdue rows first ({@link #expireOverdueForAddressee}), so an item can
     * never stay answerable past its deadline just because nobody tried to answer it.</p>
     */
    @Transactional
    public List<UserQuestion> findProjection(String userId, String state, int limit) {
        String effectiveState = normalizeProjectionState(state);
        int size = normalizeProjectionLimit(limit);
        UUID addressee = parseUserId(userId);
        expireOverdueForAddressee(addressee, now());
        return questions.findByAddresseeUserIdAndStateOrderByCreatedAtDesc(addressee,
                effectiveState, PageRequest.of(0, size));
    }

    /**
     * BL-423: the list and its badge count must come from <b>one</b> snapshot.
     *
     * <p>{@link #findProjection} + {@link #pendingCount} each read their own {@code now} inside
     * their own transaction. A {@code expiresAt} that falls between the two made a single response
     * contradict itself: the row was still in {@code items} while {@code pendingCount} had already
     * excluded it — the badge said 0 while the card was still on screen. Here the clock is read
     * once, the lazy settle runs before both reads, and both reads share the transaction, so
     * "listed" and "counted" can no longer disagree.</p>
     *
     * <p>The count stays pending-only on purpose (the badge answers "how many are waiting for me",
     * independent of which page of history was requested).</p>
     */
    @Transactional
    public ProjectionSnapshot findProjectionWithCount(String userId, String state, int limit) {
        String effectiveState = normalizeProjectionState(state);
        int size = normalizeProjectionLimit(limit);
        UUID addressee = parseUserId(userId);
        Instant at = now();
        expireOverdueForAddressee(addressee, at);
        List<UserQuestion> items = questions.findByAddresseeUserIdAndStateOrderByCreatedAtDesc(
                addressee, effectiveState, PageRequest.of(0, size));
        long pending = questions.countByAddresseeUserIdAndState(addressee,
                UserQuestion.STATE_PENDING);
        return new ProjectionSnapshot(items, pending);
    }

    /** BL-423: one request's list plus badge, both read at a single {@code now}. */
    public record ProjectionSnapshot(List<UserQuestion> items, long pendingCount) {
    }

    private static String normalizeProjectionState(String state) {
        String effectiveState = (state == null || state.isBlank())
                ? UserQuestion.STATE_PENDING
                : state;
        if (!KNOWN_STATES.contains(effectiveState)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "state must be one of pending/answered/expired/cancelled");
        }
        return effectiveState;
    }

    private static int normalizeProjectionLimit(int limit) {
        return limit <= 0 ? DEFAULT_PROJECTION_LIMIT : Math.min(limit, MAX_PROJECTION_LIMIT);
    }

    /**
     * {@code pendingCount} of the projection for one addressee. The lazy settle runs before the
     * aggregate, so the badge agrees with the items and drops at the deadline.
     */
    @Transactional
    public long pendingCount(String userId) {
        UUID addressee = parseUserId(userId);
        expireOverdueForAddressee(addressee, now());
        return questions.countByAddresseeUserIdAndState(addressee, UserQuestion.STATE_PENDING);
    }

    /** Addressee-scoped single read; a non-addressee and a missing row are the same 404. */
    @Transactional
    public UserQuestion findForAddressee(UUID questionId, String userId) {
        expireOverdueQuestion(questionId, now());
        return questions.findByIdAndAddresseeUserId(questionId, parseUserId(userId))
                .orElseThrow(UserQuestionService::notFound);
    }

    /**
     * T5.10 single read for {@code GET /api/v1/user-questions/{id}}: the addressee, <b>or</b> a
     * session-visible reader (owner / invited enabled HUMAN participant — the frozen
     * {@link SessionReadAccess} read rule, so this face agrees with the session read face instead of
     * inventing a second visibility predicate).
     *
     * <p>Everybody else gets the <b>same</b> {@code 404 QUESTION_NOT_FOUND} as a nonexistent id:
     * there is no 403 branch, and a session-level refusal must not become a different code either
     * (otherwise the route leaks that the row exists). The reader is never granted the answer right
     * here — that is {@link #answer}'s addressee-only check.</p>
     */
    @Transactional
    public UserQuestion findReadable(UUID questionId, String userId) {
        expireOverdueQuestion(questionId, now());
        UserQuestion row = questions.findById(questionId).orElseThrow(UserQuestionService::notFound);
        if (isAddressee(row, userId)) {
            return row;
        }
        if (!isSessionVisible(row, userId)) {
            throw notFound();
        }
        return row;
    }

    /**
     * V13 lazy expiry for the inbox faces: one conditional statement settles every overdue
     * {@code pending} row of this addressee. Scoped by addressee so a read never writes another
     * user's inbox, and only when a row actually moved is a lifecycle line emitted.
     */
    private void expireOverdueForAddressee(UUID addresseeUserId, Instant now) {
        int changed = questions.settleExpiredForAddressee(addresseeUserId, now);
        if (changed > 0) {
            logSettled(UserQuestion.STATE_EXPIRED,
                    "addresseeUserId=" + addresseeUserId + " reason=read_after_deadline", changed);
        }
    }

    /** Same lazy expiry for one row (single-read faces); a missing/terminal row is a no-op. */
    private void expireOverdueQuestion(UUID questionId, Instant now) {
        int changed = questions.settleExpiredById(questionId, now);
        if (changed > 0) {
            logSettled(UserQuestion.STATE_EXPIRED,
                    "questionId=" + questionId + " reason=read_after_deadline", changed);
        }
    }

    /** True when this question is addressed to {@code userId} (the only principal that may answer). */
    public static boolean isAddressee(UserQuestion row, String userId) {
        return row.getAddresseeUserId() != null && userId != null
                && row.getAddresseeUserId().toString().equalsIgnoreCase(userId.trim());
    }

    /**
     * Session-visible = the frozen D1/D1b read rule ({@code SessionReadAccess}), applied to the
     * session the question belongs to. Any refusal (unknown/archived session, missing workspace
     * context) collapses into "not visible" so the caller can answer with one uniform 404.
     */
    private boolean isSessionVisible(UserQuestion row, String userId) {
        if (userId == null || userId.isBlank() || row.getSessionId() == null) {
            return false;
        }
        try {
            var session = sessions.findById(row.getSessionId()).orElse(null);
            if (session == null) {
                return false;
            }
            return sessionReadAccess
                    .resolve(userId, session.getWorkspaceId(), row.getSessionId().toString())
                    .access()
                    .readAllowed();
        } catch (CpApiException notVisible) {
            return false;
        }
    }

    // ---------------------------------------------------------------------------------------
    // validation / logging helpers
    // ---------------------------------------------------------------------------------------

    private static String requirePrompt(String prompt) {
        String body = prompt == null ? "" : prompt.trim();
        if (body.isEmpty()) {
            throw new CpApiException(HttpStatus.BAD_GATEWAY, "AGENT_EVENT_INVALID",
                    "The question is empty");
        }
        if (body.length() > MAX_PROMPT_LENGTH) {
            throw new CpApiException(HttpStatus.BAD_GATEWAY, "AGENT_EVENT_INVALID",
                    "The question exceeds the " + MAX_PROMPT_LENGTH + " character limit");
        }
        return body;
    }

    private static String requireAnswer(String answer) {
        String body = answer == null ? "" : answer.trim();
        if (body.isEmpty()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "answer is required");
        }
        if (body.length() > MAX_ANSWER_LENGTH) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "answer exceeds the " + MAX_ANSWER_LENGTH + " character limit");
        }
        return body;
    }

    private static void requireRunOwnership(ChatRun run, String expectedSessionId,
            String expectedRunId, String userId, String workspaceId) {
        if (!userId.equals(run.getUserId()) || !workspaceId.equals(run.getWorkspaceId())
                || !expectedSessionId.equals(run.getSessionId())) {
            throw new CpApiException(HttpStatus.BAD_GATEWAY, "AGENT_EVENT_ID_MISMATCH",
                    "User question ownership does not match the active chat run");
        }
        if (!expectedRunId.equals(run.getId().toString())) {
            throw new CpApiException(HttpStatus.BAD_GATEWAY, "AGENT_EVENT_ID_MISMATCH",
                    "User question run id does not match the active chat run");
        }
    }

    private static UUID parseRunId(String runId) {
        try {
            return UUID.fromString(runId);
        } catch (RuntimeException invalid) {
            throw new CpApiException(HttpStatus.BAD_GATEWAY, "AGENT_EVENT_ID_MISMATCH",
                    "The user question event carries an invalid runId", invalid);
        }
    }

    private static UUID parseUserId(String userId) {
        try {
            return UUID.fromString(userId);
        } catch (RuntimeException invalid) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "userId is not a uuid", invalid);
        }
    }

    private static CpApiException notFound() {
        return new CpApiException(HttpStatus.NOT_FOUND, "QUESTION_NOT_FOUND",
                "User question not found");
    }

    /** Audit detail: identity + state + length, never the body (spec §5.2). */
    private static String auditDetail(UserQuestion row, int answerLength) {
        return "{\"questionId\":\"" + row.getId() + "\",\"sessionId\":\"" + row.getSessionId()
                + "\",\"state\":\"" + UserQuestion.STATE_ANSWERED + "\",\"answerLength\":"
                + answerLength + "}";
    }

    private static void logSettled(String targetState, String scope, int count) {
        if (UserQuestion.STATE_CANCELLED.equals(targetState)) {
            logger.info("[LIFECYCLE] service=cp event=run_question_cancelled {} count={}", scope, count);
        } else {
            logger.info("[LIFECYCLE] service=cp event=run_question_expired {} count={}", scope, count);
        }
    }

    /** Test/diagnostic seam: the state a fresh read would report, regardless of the JPA cache. */
    @Transactional(readOnly = true)
    public Optional<String> stateOf(UUID questionId) {
        return questions.findStateById(questionId);
    }

    // ---------------------------------------------------------------------------------------
    // G3-a C4: agent resume claim read mouth (internal service surface)
    // ---------------------------------------------------------------------------------------

    /**
     * G3-a C4: the newest waiting row of one run, as an envelope view for the Agent's
     * resume claim (A2). Read-only, internal-service surface:
     *
     * <ul>
     *   <li>{@code pending} (unexpired) → the agent re-arms its local waiter;
     *       a pending row whose deadline has passed is lazily settled to {@code expired}
     *       here, same discipline as the user-facing read faces — the agent then sees
     *       "no row" and maps it to {@code no_answer}.</li>
     *   <li>{@code answered} → the durable answer envelope; the run resumes from it
     *       instead of asking the human a second time.</li>
     *   <li>anything else (expired/cancelled/absent) → empty.</li>
     * </ul>
     *
     * <p>Minimisation (spec/session/user-channel.md §5.2): the question prompt NEVER leaves
     * CP on this mouth — the agent already holds it in its checkpoint input projection
     * (G3-a §0-2). Only the answer crosses, and only inside the service trust domain
     * (same rule as the respond callback).</p>
     */
    @Transactional(readOnly = true)
    public Optional<AgentWaitingView> agentWaitingRow(String runId) {
        UUID id;
        try {
            id = UUID.fromString(runId);
        } catch (RuntimeException invalid) {
            return Optional.empty();
        }
        Optional<UserQuestion> found = questions.findFirstByRunIdOrderByCreatedAtDescIdDesc(id);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        UserQuestion row = found.get();
        if (UserQuestion.STATE_PENDING.equals(row.getState()) && row.getExpiresAt() != null
                && !row.getExpiresAt().isAfter(now())) {
            questions.settleExpiredById(row.getId(), now());
            return Optional.empty();
        }
        if (UserQuestion.STATE_PENDING.equals(row.getState())
                || UserQuestion.STATE_ANSWERED.equals(row.getState())) {
            return Optional.of(new AgentWaitingView(row.getId().toString(), row.getState(),
                    row.getAnswer(), row.getExpiresAt()));
        }
        return Optional.empty();
    }

    /** G3-a C4 envelope: {@code answer} is non-null only in the {@code answered} state. */
    public record AgentWaitingView(String questionId, String state, String answer, Instant expiresAt) {
    }
}
