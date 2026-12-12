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
    public record Preflight(String branchId) {}
    public <T> T inNewTransaction(Supplier<T> work) {
        return traceTransaction.execute(status -> work.get());
    }
    public Preflight preflight(String sessionId, String userId, String workspaceId,
                               String requestedBranchId, boolean followUpAdmission,
                               String idempotencyKey) {
        return preflight(sessionId, userId, workspaceId, requestedBranchId, followUpAdmission,
                idempotencyKey, List.of());
    }
    public Preflight preflight(String sessionId, String userId, String workspaceId,
                               String requestedBranchId, boolean followUpAdmission,
                               String idempotencyKey, List<UUID> agentPrincipalIds) {
        Session session = admission.bindOrValidateAgentSession(sessionId, userId, workspaceId);
        rejectDisabledPrincipals(agentPrincipalIds, false);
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
    public void rejectDisabledPrincipals(List<UUID> principalIds) {
        rejectDisabledPrincipals(principalIds, false);
    }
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
        messageRepository.save(userMessage);
        messageRepository.flush();
        if (Message.VISIBILITY_USER.equals(effectiveVisibility)) {
            sessionTitleDeriver.applyToFirstMessage(session, content);
        }
        chatAttachmentService.linkToMessage(attachmentIds, userMessage.getId().toString());
        return userMessage;
    }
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
