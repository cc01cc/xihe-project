package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.auth.entity.UserQuestion;
import com.cc01cc.p.xihe.cp.event.TriggerEventPublisher;
import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import com.cc01cc.p.xihe.cp.policy.PolicyRequest;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.policy.ToolShape;
import com.cc01cc.p.xihe.cp.chat.repository.ChatApprovalRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserQuestionRepository;
import com.cc01cc.p.xihe.cp.chat.service.SessionReadAccess;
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

@Service
public class UserQuestionService {
    private static final Logger logger = LoggerFactory.getLogger(UserQuestionService.class);
    public static final int MAX_PROMPT_LENGTH = 2000;
    public static final int MAX_ANSWER_LENGTH = 2000;
    private static final int DEFAULT_PROJECTION_LIMIT = 20;
    private static final int MAX_PROJECTION_LIMIT = 100;
    private static final List<String> APPROVAL_LIVE_STATES =
            List.of("pending", "dispatching", "dispatch_unknown");
    private static final List<String> SETTLE_TARGETS =
            List.of(UserQuestion.STATE_EXPIRED, UserQuestion.STATE_CANCELLED);
    private static final List<String> KNOWN_STATES = List.of(UserQuestion.STATE_PENDING,
            UserQuestion.STATE_ANSWERED, UserQuestion.STATE_EXPIRED, UserQuestion.STATE_CANCELLED);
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
    private TriggerEventPublisher triggerEvents;
    @Autowired(required = false)
    public void setTriggerEvents(TriggerEventPublisher triggerEvents) {
        this.triggerEvents = triggerEvents;
    }
    @Autowired(required = false)
    private SessionParticipantRepository participantRepository;
    private final RequesterAuthority requesterAuthority;
    private final Clock clock;
    private DecisionGuardGrantReader decisionGuardGrants;
    @Autowired(required = false)
    public void setDecisionGuardGrants(DecisionGuardGrantReader decisionGuardGrants) {
        this.decisionGuardGrants = decisionGuardGrants;
    }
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
    private Instant now() {
        return clock.instant();
    }
    @Transactional
    public UserQuestion recordPending(String expectedSessionId, String expectedRunId, String userId,
            String workspaceId, String prompt, Instant expiresAt, UUID askedByParticipantId) {
        String body = requirePrompt(prompt);
        UUID runId = parseRunId(expectedRunId);
        ChatRun run = runs.findByIdForUpdate(runId).orElseThrow(() -> new CpApiException(
                HttpStatus.BAD_GATEWAY, "AGENT_EVENT_ID_MISMATCH",
                "User question references an unknown chat run"));
        requireRunOwnership(run, expectedSessionId, expectedRunId, userId, workspaceId);
        requireQuestionSurface(run, askedByParticipantId);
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
        UserQuestion row = new UserQuestion(UUID.fromString(run.getSessionId()), runId,
                askedByParticipantId, UUID.fromString(run.getUserId()), body, expiresAt);
        UserQuestion saved = questions.save(row);
        publishUserQuestionAsked(saved, run);
        logger.info("[LIFECYCLE] service=cp event=run_question_asked questionId={} sessionId={}"
                        + " runId={} promptLength={}", saved.getId(), run.getSessionId(),
                expectedRunId, body.length());
        return saved;
    }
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
    private void requireQuestionSurface(ChatRun run, UUID askedByParticipantId) {
        if (participantRepository == null) {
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
    public UserQuestion answer(UUID questionId, String userId, String answer) {
        UUID addressee = parseUserId(userId);
        Instant now = clock.instant();
        UserQuestion delivered = transactionTemplate.execute(status -> deliverAnswer(
                questionId, userId, addressee, answer, now));
        if (delivered != null) {
            return delivered;
        }
        String state = questions.findStateById(questionId).orElse(null);
        if (state == null) {
            throw notFound();
        }
        if (!UserQuestion.STATE_PENDING.equals(state)) {
            if (UserQuestion.STATE_EXPIRED.equals(state) && deadlinePassed(questionId, now)) {
                throw new CpApiException(HttpStatus.CONFLICT, "QUESTION_EXPIRED",
                        "This question has expired");
            }
            throw new CpApiException(HttpStatus.CONFLICT, "QUESTION_ALREADY_SETTLED",
                    "This question was already settled");
        }
        questions.settlePending(questionId, UserQuestion.STATE_EXPIRED, now());
        logger.info("[LIFECYCLE] service=cp event=run_question_expired questionId={}"
                + " reason=answer_after_deadline", questionId);
        throw new CpApiException(HttpStatus.CONFLICT, "QUESTION_EXPIRED",
                "This question has expired");
    }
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
    private boolean deadlinePassed(UUID questionId, Instant at) {
        return questions.findById(questionId)
                .map(row -> row.getExpiresAt() != null && !row.getExpiresAt().isAfter(at))
                .orElse(false);
    }
    private UserQuestion deliverAnswer(UUID questionId, String userId, UUID addressee, String rawAnswer,
            Instant now) {
        UserQuestion row = questions.findById(questionId).orElseThrow(UserQuestionService::notFound);
        if (!addressee.equals(row.getAddresseeUserId()) && !holdsApproveAuthority(row, userId)) {
            throw notFound();
        }
        String body = requireAnswer(rawAnswer);
        if (questions.markAnswered(questionId, body, now) != 1) {
            return null;
        }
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
    @Transactional
    public List<UserQuestion> findProjection(String userId, String state, int limit) {
        String effectiveState = normalizeProjectionState(state);
        int size = normalizeProjectionLimit(limit);
        UUID addressee = parseUserId(userId);
        expireOverdueForAddressee(addressee, now());
        return questions.findByAddresseeUserIdAndStateOrderByCreatedAtDesc(addressee,
                effectiveState, PageRequest.of(0, size));
    }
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
    @Transactional
    public long pendingCount(String userId) {
        UUID addressee = parseUserId(userId);
        expireOverdueForAddressee(addressee, now());
        return questions.countByAddresseeUserIdAndState(addressee, UserQuestion.STATE_PENDING);
    }
    @Transactional
    public UserQuestion findForAddressee(UUID questionId, String userId) {
        expireOverdueQuestion(questionId, now());
        return questions.findByIdAndAddresseeUserId(questionId, parseUserId(userId))
                .orElseThrow(UserQuestionService::notFound);
    }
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
    private void expireOverdueForAddressee(UUID addresseeUserId, Instant now) {
        int changed = questions.settleExpiredForAddressee(addresseeUserId, now);
        if (changed > 0) {
            logSettled(UserQuestion.STATE_EXPIRED,
                    "addresseeUserId=" + addresseeUserId + " reason=read_after_deadline", changed);
        }
    }
    private void expireOverdueQuestion(UUID questionId, Instant now) {
        int changed = questions.settleExpiredById(questionId, now);
        if (changed > 0) {
            logSettled(UserQuestion.STATE_EXPIRED,
                    "questionId=" + questionId + " reason=read_after_deadline", changed);
        }
    }
    public static boolean isAddressee(UserQuestion row, String userId) {
        return row.getAddresseeUserId() != null && userId != null
                && row.getAddresseeUserId().toString().equalsIgnoreCase(userId.trim());
    }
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
    @Transactional(readOnly = true)
    public Optional<String> stateOf(UUID questionId) {
        return questions.findStateById(questionId);
    }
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
    public record AgentWaitingView(String questionId, String state, String answer, Instant expiresAt) {
    }
}
