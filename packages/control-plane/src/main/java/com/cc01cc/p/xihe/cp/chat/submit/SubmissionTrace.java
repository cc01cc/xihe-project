package com.cc01cc.p.xihe.cp.chat.submit;

import com.cc01cc.p.xihe.cp.chat.SessionTitleDeriver;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Message;
import com.cc01cc.p.xihe.cp.chat.entity.MessageRole;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.files.ChatAttachmentService;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.MessageRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionFollowUpItemRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.chat.service.BranchPathService;
import com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService;
import com.cc01cc.p.xihe.cp.principal.service.AgentAvailabilityGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * task-1232 split (cp-chat-submission-service), cut 3: the task-931 three-transaction trace.
 *
 * <p>D-1934/R65 split one send into three independent transactions (refusal gates → user Message →
 * admission) so a refused or rolling-back admission can never take the user's words with it. All
 * seven members that implement that split moved here together; they are one contract, and none of
 * them is used by any other path.</p>
 *
 * <p>Behaviour unchanged: same order, same REQUIRES_NEW boundaries, same codes/wording, same
 * "failure trace never replaces the original error" rule.</p>
 */
@Component
public class SubmissionTrace {

    private static final Logger logger = LoggerFactory.getLogger(SubmissionTrace.class);

    private final SessionRepository sessionRepository;
    private final ChatRunRepository chatRunRepository;
    private final MessageRepository messageRepository;
    private final SessionFollowUpItemRepository followUpItemRepository;
    private final BranchPathService branchPathService;
    private final ChatAttachmentService chatAttachmentService;
    private final SessionTitleDeriver sessionTitleDeriver;
    /** PLAN-0414 T1.4: a template/revision conflict is a refusal and must precede the Message write. */
    private final com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService apiRequestTemplates;
    private final SubmissionAdmission admission;
    private final SessionParticipantService sessionParticipantService;
    private final AgentPrincipalRepository agentPrincipalRepository;
    private final TransactionTemplate traceTransaction;

    public SubmissionTrace(SessionRepository sessionRepository,
                           ChatRunRepository chatRunRepository,
                           MessageRepository messageRepository,
                           SessionFollowUpItemRepository followUpItemRepository,
                           BranchPathService branchPathService,
                           ChatAttachmentService chatAttachmentService,
                           SessionTitleDeriver sessionTitleDeriver,
                           com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService apiRequestTemplates,
                           SubmissionAdmission admission,
                           SessionParticipantService sessionParticipantService,
                           AgentPrincipalRepository agentPrincipalRepository,
                           PlatformTransactionManager transactionManager) {
        this.sessionRepository = sessionRepository;
        this.chatRunRepository = chatRunRepository;
        this.messageRepository = messageRepository;
        this.followUpItemRepository = followUpItemRepository;
        this.branchPathService = branchPathService;
        this.chatAttachmentService = chatAttachmentService;
        this.sessionTitleDeriver = sessionTitleDeriver;
        this.apiRequestTemplates = apiRequestTemplates;
        this.admission = admission;
        this.sessionParticipantService = sessionParticipantService;
        this.agentPrincipalRepository = agentPrincipalRepository;
        this.traceTransaction = new TransactionTemplate(transactionManager);
        this.traceTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** task-931: what the preflight transaction proved before the Message may be written. */
    public record Preflight(String branchId) {}

    public <T> T inNewTransaction(Supplier<T> work) {
        return traceTransaction.execute(status -> work.get());
    }

    /**
     * task-931 (D-1934 / R65): all *refusal* gates, in their own transaction.
     *
     * <p>This deliberately runs before the independent Message transaction. A refused send (wrong
     * owner, missing/disabled principal, deleting Session, undrained follow-up queue, run cap,
     * invalid branch) must still write nothing — that contract predates R65 and is pinned by
     * existing tests. The gate is repeated inside admission so a race between the two transactions
     * still cannot create a Run.</p>
     */
    public Preflight preflight(String sessionId, String userId, String workspaceId,
                               String requestedBranchId, boolean followUpAdmission,
                               String idempotencyKey) {
        return preflight(sessionId, userId, workspaceId, requestedBranchId, followUpAdmission,
                idempotencyKey, List.of());
    }

    /**
     * D-2002 / task-1984 / task-1994: the same refusal gates, plus the AGENT-responder availability
     * check for a Run-bearing submission. {@code agentPrincipalIds} is the responder set the caller
     * resolved from the durable delivery audience (explicit TO/as), not a re-read of the roster.
     *
     * <p>An empty set is a message-only or explicit-empty-TO send: task-1365 keeps "no TO ⇒ no Agent
     * is invoked" a legal product path, so a disabled Agent must not turn a plain message into a
     * refusal. The read here is deliberately unlocked; the admission recheck below takes the same
     * principal row lock lifecycle uses.</p>
     */
    public Preflight preflight(String sessionId, String userId, String workspaceId,
                               String requestedBranchId, boolean followUpAdmission,
                               String idempotencyKey, List<UUID> agentPrincipalIds) {
        Session session = admission.bindOrValidateAgentSession(sessionId, userId, workspaceId);
        rejectDisabledPrincipals(agentPrincipalIds, false);
        // A template/revision conflict is a refusal only when this submission creates a Run.
        // A message-only send (empty TO / human-only notification) never reaches a model, so a
        // missing or partial template binding must not block persisting the user Message.
        if (!agentPrincipalIds.isEmpty()) {
            apiRequestTemplates.admissionSnapshot(session);
        }
        if (session.getDeleteRequestedAt() != null) {
            throw new CpApiException(HttpStatus.CONFLICT, "SESSION_DELETING",
                    "Session deletion is in progress");
        }
        if (!followUpAdmission && followUpItemRepository.countBySessionIdAndStatusIn(
                sessionId, SessionFollowUpItemRepository.OUTSTANDING_STATUSES) > 0) {
            throw new CpApiException(HttpStatus.CONFLICT, "FOLLOW_UP_QUEUE_NOT_EMPTY",
                    "Follow-up queue must be drained before sending a normal Chat message");
        }
        admission.rejectConcurrentSubmission(sessionId, userId, idempotencyKey);
        if (requestedBranchId == null || requestedBranchId.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "branchId is required");
        }
        return new Preflight(branchPathService.resolveVisibility(sessionId, requestedBranchId).currentBranchId());
    }

    /**
     * D-2002 / task-1984 / task-1994: the submission-time fail-closed gate for an AGENT responder.
     *
     * <p>A disabled Agent stays listed in {@code session_participants} until enable restores it, so a
     * real {@code POST /api/v1/chat} could otherwise persist a Run before anyone noticed it was
     * disabled. The existing roster checks already refuse an explicit TO/as target whose roster row
     * is disabled; this gate also covers the historical single-responder row (which could not be
     * marked disabled) and
     * answers the stable {@code AGENT_PRINCIPAL_DISABLED} code that {@link AgentAvailabilityGuard}
     * owns, so a refusal can be told apart from a missing recipient.</p>
     *
     * <p>Only AGENT responders are refused: a send with no AGENT responder (an ordinary message or a
     * HUMAN-only TO) never reaches this method. Preflight uses the unlocked read (a refusal writes
     * nothing); admission calls {@link #lockAndRejectDisabledPrincipals(List)} so the lifecycle
     * disable's {@code findByIdForUpdate} cannot commit between the recheck and the ChatRun insert.</p>
     */
    public void rejectDisabledPrincipals(List<UUID> principalIds) {
        rejectDisabledPrincipals(principalIds, false);
    }

    /**
     * task-1994: the admission-time recheck. The caller must already hold the Session row lock and
     * must insert the ChatRun in this same transaction. {@code AgentLifecycleService.disable()} writes
     * the same principal row with {@code findByIdForUpdate}, so a disable that commits before this
     * read is refused, and one that arrives after blocks until the Run insert commits (it then
     * cancels the newly-visible run in its post-commit cleanup).
     */
    public void lockAndRejectDisabledPrincipals(List<UUID> principalIds) {
        rejectDisabledPrincipals(principalIds, true);
    }

    private void rejectDisabledPrincipals(List<UUID> principalIds, boolean locked) {
        if (principalIds == null || principalIds.isEmpty()) {
            return;
        }
        List<UUID> ordered = principalIds.stream()
                .filter(Objects::nonNull)
                .distinct()
                .sorted()
                .toList();
        for (UUID principalId : ordered) {
            AgentPrincipal principal = (locked
                    ? agentPrincipalRepository.findByIdForUpdate(principalId)
                    : agentPrincipalRepository.findById(principalId))
                    .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                            "AGENT_PRINCIPAL_NOT_FOUND", "Agent principal not found"));
            if (!AgentAvailabilityGuard.isActivelyUsable(principal)) {
                throw new CpApiException(HttpStatus.CONFLICT, "AGENT_PRINCIPAL_DISABLED",
                        "Agent principal is disabled");
            }
        }
    }

    /**
     * task-931 step 2: the user Message commits on its own, before model resolution or the Run
     * insert. A retry of the immediately preceding failed user Message reuses that row instead of
     * inserting a second copy — "retry" must not duplicate the user's words.
     */
    public Message persistUserMessage(String sessionId, String userId, String workspaceId,
                                      String branchId, String content, String attachmentsJson,
                                      List<String> attachmentIds, String messageVisibility,
                                      String deliveryJson) {
        UUID sessionUuid = UUID.fromString(sessionId);
        Session session = sessionRepository.findByIdForUpdate(sessionUuid)
                .filter(candidate -> userId.equals(candidate.getUserId())
                        && Objects.equals(workspaceId, candidate.getWorkspaceId())
                        && !candidate.isArchived())
                .orElseThrow(SubmissionAdmission::agentSessionForbidden);
        String effectiveVisibility =
                messageVisibility == null ? Message.VISIBILITY_USER : messageVisibility;
        if (Message.VISIBILITY_USER.equals(effectiveVisibility)) {
            Message retryTarget = findFailedRetryTarget(sessionId, branchId, content,
                    attachmentsJson, deliveryJson);
            if (retryTarget != null) {
                chatAttachmentService.linkToMessage(attachmentIds, retryTarget.getId().toString());
                logger.info("[LIFECYCLE] service=cp event=chat_failed_message_reused sessionId={} messageId={}",
                        sessionId, retryTarget.getId());
                return retryTarget;
            }
        }
        Message userMessage = new Message(sessionId, MessageRole.USER, content);
        userMessage.setVisibility(effectiveVisibility);
        userMessage.setBranchId(branchId);
        userMessage.setAttachments(attachmentsJson);
        userMessage.setDelivery(deliveryJson);
        // No run_id yet: the Message is durable even if the Run never becomes admissible. The
        // successful admission (or the failed trace) links it below.
        messageRepository.save(userMessage);
        // The Files binding reads messages through JdbcTemplate; flush this JPA insert first so
        // the same transaction's attachment binding sees the row it is about to reference.
        messageRepository.flush();
        if (Message.VISIBILITY_USER.equals(effectiveVisibility)) {
            sessionTitleDeriver.applyToFirstMessage(session, content);
        }
        chatAttachmentService.linkToMessage(attachmentIds, userMessage.getId().toString());
        return userMessage;
    }

    /**
     * The newest visible user Message on this branch, when its Run failed. Same content /
     * attachments / delivery ⇒ this send is the retry of that failed send, not a new turn.
     */
    private Message findFailedRetryTarget(String sessionId, String branchId, String content,
                                          String attachmentsJson, String deliveryJson) {
        List<Message> newest = messageRepository.findLatestPage(
                sessionId, org.springframework.data.domain.PageRequest.of(0, 200));
        for (Message candidate : newest) {
            if (!Message.VISIBILITY_USER.equals(candidate.getVisibility())) {
                continue;
            }
            if (!branchId.equals(candidate.getBranchId())) {
                continue;
            }
            if (!Objects.equals(content, candidate.getContent())
                    || !Objects.equals(attachmentsJson, candidate.getAttachments())
                    || !Objects.equals(deliveryJson, candidate.getDelivery())) {
                return null;
            }
            if (candidate.getRunId() == null || candidate.getRunId().isBlank()) {
                return null;
            }
            ChatRun run = chatRunRepository.findById(UUID.fromString(candidate.getRunId())).orElse(null);
            if (run != null && sessionId.equals(run.getSessionId())
                    && "failed".equals(run.getStatus()) && run.getErrorCode() != null) {
                return candidate;
            }
            return null;
        }
        return null;
    }

    /**
     * task-931 step 3b: the admission transaction rolled back. Record the failure as its own
     * terminal Run linked to the already-committed user Message, so the conversation still answers
     * "who sent what, and why it failed" after a reload. A failure here must never replace the
     * original error the caller is about to receive.
     */
    public void recordFailedSubmission(String runId, String sessionId, String userId, String workspaceId,
                                       String branchId, String idempotencyKey, String requestHash,
                                       String provider, String model, String toolMode,
                                       String userMessageId, RuntimeException failure) {
        try {
            inNewTransaction(() -> {
                ChatRun trace = new ChatRun(runId, sessionId, userId, workspaceId,
                        idempotencyKey, requestHash, provider, model, toolMode, "failed");
                trace.setOrigin(ChatRun.ORIGIN_USER_SUBMISSION);
                trace.setBranchId(branchId);
                trace.setUserMessageId(userMessageId);
                trace.setTerminalOutcome("error");
                trace.setTerminalAt(Instant.now());
                trace.setErrorCode(failureCode(failure));
                trace.setErrorDetail(failureDetail(failure));
                chatRunRepository.saveAndFlush(trace);
                Message message = messageRepository.findById(UUID.fromString(userMessageId)).orElse(null);
                if (message != null) {
                    message.setRunId(runId);
                    messageRepository.save(message);
                }
                logger.info("[LIFECYCLE] service=cp event=chat_submission_failed_traced sessionId={} runId={} "
                                + "messageId={} errorCode={}",
                        sessionId, runId, userMessageId, trace.getErrorCode());
                return Boolean.TRUE;
            });
        } catch (RuntimeException traceFailure) {
            logger.error("[LIFECYCLE] service=cp event=chat_submission_failed_trace_write_failed "
                            + "sessionId={} runId={} messageId={} failureType={}",
                    sessionId, runId, userMessageId, traceFailure.getClass().getSimpleName());
        }
    }

    private static String failureCode(RuntimeException failure) {
        if (failure instanceof CpApiException api && api.getCode() != null && !api.getCode().isBlank()) {
            return api.getCode();
        }
        if (failure instanceof DataIntegrityViolationException) {
            return "CHAT_ADMISSION_CONFLICT";
        }
        return "CHAT_SUBMISSION_FAILED";
    }

    private static String failureDetail(RuntimeException failure) {
        String detail = failure.getMessage();
        if (detail == null || detail.isBlank()) {
            detail = failure.getClass().getSimpleName();
        }
        return detail.length() <= 2000 ? detail : detail.substring(0, 2000);
    }
}
