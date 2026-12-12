package com.cc01cc.p.xihe.cp.chat.persist;

import com.cc01cc.p.xihe.cp.chat.ChatModelResolutionService;
import com.cc01cc.p.xihe.cp.chat.SessionTitleDeriver;
import com.cc01cc.p.xihe.cp.chat.submit.SubmissionAdmission;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Message;
import com.cc01cc.p.xihe.cp.chat.entity.MessageRole;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.files.ChatAttachmentService;
import com.cc01cc.p.xihe.cp.plugin.PluginRunCatalogSnapshotService;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.InboxRepository;
import com.cc01cc.p.xihe.cp.chat.repository.MessageRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionFollowUpItemRepository;
import com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService;
import com.cc01cc.p.xihe.cp.chat.service.BranchPathService;
import com.cc01cc.p.xihe.cp.chat.service.SessionGrantService;
import com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService;
import com.cc01cc.p.xihe.cp.skill.SkillCatalogSnapshotService;
import tools.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Component
public class SubmissionPersistence {
    private static final Logger logger = LoggerFactory.getLogger(SubmissionPersistence.class);
    private static final Duration LEASE_TTL = Duration.ofMinutes(10);
    private final ChatRunRepository chatRunRepository;
    private final InboxRepository inboxRepository;
    private final MessageRepository messageRepository;
    private final SessionFollowUpItemRepository followUpItemRepository;
    private final BranchPathService branchPathService;
    private final SessionParticipantService sessionParticipantService;
    private final ChatModelResolutionService modelResolution;
    private final SkillCatalogSnapshotService skillCatalogSnapshots;
    private final PluginRunCatalogSnapshotService pluginCatalogSnapshots;
    private final ChatAttachmentService chatAttachmentService;
    private final SessionTitleDeriver sessionTitleDeriver;
    private final ApiRequestTemplateService apiRequestTemplates;
    private final SubmissionAdmission admission;
    private final com.cc01cc.p.xihe.cp.chat.RunConfigFreeze runConfigFreeze;
    private final org.springframework.beans.factory.ObjectProvider<SessionGrantService> sessionGrants;
    public SubmissionPersistence(ChatRunRepository chatRunRepository,
                                 InboxRepository inboxRepository,
                                 MessageRepository messageRepository,
                                 SessionFollowUpItemRepository followUpItemRepository,
                                 BranchPathService branchPathService,
                                 SessionParticipantService sessionParticipantService,
                                 ChatModelResolutionService modelResolution,
                                 SkillCatalogSnapshotService skillCatalogSnapshots,
                                 PluginRunCatalogSnapshotService pluginCatalogSnapshots,
                                 ChatAttachmentService chatAttachmentService,
                                 SessionTitleDeriver sessionTitleDeriver,
                                 ApiRequestTemplateService apiRequestTemplates,
                                 SubmissionAdmission admission,
                                 com.cc01cc.p.xihe.cp.chat.RunConfigFreeze runConfigFreeze,
                                 org.springframework.beans.factory.ObjectProvider<SessionGrantService> sessionGrants) {
        this.chatRunRepository = chatRunRepository;
        this.inboxRepository = inboxRepository;
        this.messageRepository = messageRepository;
        this.followUpItemRepository = followUpItemRepository;
        this.branchPathService = branchPathService;
        this.sessionParticipantService = sessionParticipantService;
        this.modelResolution = modelResolution;
        this.skillCatalogSnapshots = skillCatalogSnapshots;
        this.pluginCatalogSnapshots = pluginCatalogSnapshots;
        this.chatAttachmentService = chatAttachmentService;
        this.sessionTitleDeriver = sessionTitleDeriver;
        this.apiRequestTemplates = apiRequestTemplates;
        this.admission = admission;
        this.runConfigFreeze = runConfigFreeze;
        this.sessionGrants = sessionGrants;
    }
    public record Persisted(ChatRun run, Message userMessage) {}
    public Persisted persist(String origin, String runId, String sessionId, String userId, String workspaceId,
                             String requestedBranchId, String idempotencyKey, String requestHash,
                             String provider, String model,
                             String toolMode, String providerConnectionId, Long connectionRevision,
                             String leaseOwner, String requestId, String content, String attachmentsJson,
                             List<String> attachmentIds,
                             String responderParticipantId,
                             boolean followUpAdmission, String messageVisibility, String deliveryJson,
                             String preResolvedBranchId, Message preexistingUserMessage) {
        Session session = admission.bindOrValidateAgentSession(sessionId, userId, workspaceId);
        SessionParticipantService.Responder admissionResponder = sessionParticipantService.responderFor(
                parseUuidOrNull(sessionId, "run_principal_stamp"),
                responderParticipantId == null || responderParticipantId.isBlank()
                        ? null : responderParticipantId);
        UUID admissionPrincipalId = admissionResponder != null
                && SessionParticipant.KIND_AGENT.equals(admissionResponder.principalKind())
                ? admissionResponder.principalId() : null;
        var requestSnapshot = apiRequestTemplates.admissionSnapshot(session);
        if (ApiRequestTemplateService.isModelBindingComplete(session)) {
            provider = session.getModelProvider();
            model = session.getModelName();
            providerConnectionId = session.getProviderConnectionId();
            connectionRevision = session.getConnectionRevision();
        } else {
            ChatModelResolutionService.Resolution resolved = modelResolution.resolve(session,
                    admissionPrincipalId == null ? null : admissionPrincipalId.toString());
            provider = resolved.provider();
            model = resolved.model();
            providerConnectionId = resolved.providerConnectionId();
            connectionRevision = resolved.connectionRevision();
        }
        if (session.getDeleteRequestedAt() != null) {
            throw new CpApiException(HttpStatus.CONFLICT, "SESSION_DELETING",
                    "Session deletion is in progress");
        }
        SessionGrantService grants = sessionGrants.getIfAvailable();
        if (grants != null) {
            String effectiveWorkspaceId = session.getWorkspaceId();
            toolMode = grants.effectiveToolMode(
                    sessionId, userId, effectiveWorkspaceId, admissionPrincipalId).mode();
            grants.requireAdmissible(sessionId, userId, effectiveWorkspaceId,
                    admissionPrincipalId == null ? null : admissionPrincipalId.toString(),
                    provider, model);
        }
        if (!followUpAdmission && followUpItemRepository.countBySessionIdAndStatusIn(
                sessionId, SessionFollowUpItemRepository.OUTSTANDING_STATUSES) > 0) {
            throw new CpApiException(HttpStatus.CONFLICT, "FOLLOW_UP_QUEUE_NOT_EMPTY",
                    "Follow-up queue must be drained before sending a normal Chat message");
        }
        admission.rejectConcurrentSubmission(sessionId, userId, idempotencyKey);
        String branchId = preResolvedBranchId;
        if (branchId == null || branchId.isBlank()) {
            if (requestedBranchId == null || requestedBranchId.isBlank()) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "branchId is required");
            }
            branchId = branchPathService.resolveVisibility(sessionId, requestedBranchId).currentBranchId();
        }
        ChatRun chatRun = new ChatRun(
                runId, sessionId, userId, workspaceId, idempotencyKey, requestHash,
                provider, model, toolMode, "accepted");
        chatRun.setOrigin(origin);
        chatRun.setBranchId(branchId);
        chatRun.setContextTemplateSnapshot(requestSnapshot);
        chatRun.setSkillsSnapshot(freezeSkillsListing(requestSnapshot, admissionPrincipalId, userId, workspaceId));
        chatRun.setPluginSnapshot(pluginCatalogSnapshots.capture(session.getId()));
        chatRun.setLeaseOwner(leaseOwner);
        chatRun.setLeaseExpiresAt(Instant.now().plus(LEASE_TTL));
        chatRun.setProviderConnectionId(providerConnectionId);
        chatRun.setConnectionRevision(connectionRevision);
        runConfigFreeze.freeze(chatRun, session, provider, model, providerConnectionId,
                connectionRevision, ApiRequestTemplateService.isModelBindingComplete(session),
                admissionResponder);
        chatRun.setAgentPrincipalId(admissionPrincipalId);
        try {
            chatRun = chatRunRepository.saveAndFlush(chatRun);
        } catch (DataIntegrityViolationException e) {
            throw admissionConflict(e);
        }
        SessionGrantService frozenGrants = sessionGrants.getIfAvailable();
        if (frozenGrants != null) {
            frozenGrants.freezeForRun(runId, sessionId, admissionPrincipalId);
        }
        runConfigFreeze.freezeProxy(chatRun, providerConnectionId);
        Message userMessage = preexistingUserMessage;
        if (userMessage == null) {
            userMessage = new Message(sessionId, MessageRole.USER, content);
            userMessage.setVisibility(messageVisibility == null ? Message.VISIBILITY_USER : messageVisibility);
            userMessage.setRunId(runId);
            userMessage.setBranchId(branchId);
            userMessage.setAttachments(attachmentsJson);
            userMessage.setDelivery(deliveryJson);
            messageRepository.save(userMessage);
            messageRepository.flush();
        } else {
            userMessage = messageRepository.findById(userMessage.getId())
                    .orElseThrow(() -> new IllegalStateException("Chat user Message is missing"));
            userMessage.setRunId(runId);
            userMessage.setBranchId(branchId);
        }
        if (Message.VISIBILITY_USER.equals(userMessage.getVisibility())) {
            sessionTitleDeriver.applyToFirstMessage(session, content);
        }
        chatRun.setUserMessageId(userMessage.getId().toString());
        chatRunRepository.save(chatRun);
        chatAttachmentService.linkToMessage(attachmentIds, userMessage.getId().toString());
        int claimedNotices = inboxRepository.claimPendingForRun(
                UUID.fromString(sessionId), UUID.fromString(runId));
        if (claimedNotices > 0) {
            logger.info("[LIFECYCLE] service=cp event=derived_inbox_claimed sessionId={} runId={} count={}",
                    sessionId, runId, claimedNotices);
        }
        return new Persisted(chatRun, userMessage);
    }
    private JsonNode freezeSkillsListing(JsonNode requestSnapshot, UUID principalId,
                                         String userId, String workspaceId) {
        return skillCatalogSnapshots.capture(requestSnapshot,
                principalId, optionalUuid(userId), optionalUuid(workspaceId));
    }
    private static UUID optionalUuid(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException notAnId) {
            return null;
        }
    }
    private UUID parseUuidOrNull(String value, String event) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException invalidUuid) {
            logger.warn("[LIFECYCLE] service=cp event={} reason={} valueLength={}", event,
                    invalidUuid.getClass().getSimpleName(), value.length());
            return null;
        }
    }
    private static CpApiException admissionConflict(DataIntegrityViolationException e) {
        String reason = e.getMostSpecificCause() != null
                ? e.getMostSpecificCause().getMessage() : e.getMessage();
        logger.warn("[LIFECYCLE] service=cp event=chat_admission_conflict reason={}", reason);
        if (reason != null && reason.contains("spawn_event_idempotency")) {
            return new CpApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_CONFLICT",
                    "Spawn event id was already used for a different request");
        }
        return new CpApiException(HttpStatus.CONFLICT, "CHAT_IN_PROGRESS",
                "Idempotency-Key already has a run for this session");
    }
    public UUID parseAttributionUuidOrNull(String value, String event) {
        return parseUuidOrNull(value, event);
    }
}
