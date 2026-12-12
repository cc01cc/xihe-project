package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.DbLockTimeout;
import com.cc01cc.p.xihe.cp.context.entity.ContextEvent;
import com.cc01cc.p.xihe.cp.context.service.ContextService;
import com.cc01cc.p.xihe.cp.context.service.EventStoreService;
import com.cc01cc.p.xihe.cp.chat.entity.Message;
import com.cc01cc.p.xihe.cp.chat.entity.MessageRole;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.entity.SessionForkRequest;
import com.cc01cc.p.xihe.cp.files.ChatAttachmentService;
import com.cc01cc.p.xihe.cp.files.FileStorageService;
import com.cc01cc.p.xihe.cp.files.SessionForkRecoveryService;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.MessageRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionForkRequestRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.chat.service.BranchPathService;
import com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService;
import com.cc01cc.p.xihe.cp.chat.service.SessionService;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import jakarta.persistence.EntityManager;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class SessionForkService {
    static final Logger logger = LoggerFactory.getLogger(SessionForkService.class);
    private final TransactionTemplate newTransaction;
    private final SessionRepository sessions;
    private SessionForkServiceSupport support;
    private final SessionForkRequestRepository forkRequests;
    private final MessageRepository messages;
    private final ChatRunRepository runs;
    private final EventStoreService eventStore;
    private final ContextService contextService;
    private final BranchPathService branchPathService;
    private final SessionService sessionService;
    private final SessionParticipantService sessionParticipantService;
    private final ChatAttachmentService attachmentService;
    private final SessionForkRecoveryService recoveryService;
    private final DbLockTimeout dbLockTimeout;
    private final ObjectMapper objectMapper;
    private final EntityManager entityManager;
    public SessionForkService(PlatformTransactionManager transactionManager,
                              SessionRepository sessions,
                              SessionForkRequestRepository forkRequests,
                              MessageRepository messages,
                              ChatRunRepository runs,
                              EventStoreService eventStore,
                              ContextService contextService,
                              BranchPathService branchPathService,
                              SessionService sessionService,
                              SessionParticipantService sessionParticipantService,
                              ChatAttachmentService attachmentService,
                              SessionForkRecoveryService recoveryService,
                              DbLockTimeout dbLockTimeout,
                              ObjectMapper objectMapper,
                              EntityManager entityManager) {
        this.newTransaction = new TransactionTemplate(transactionManager);
        this.newTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.sessions = sessions;
        this.support = new SessionForkServiceSupport(
                this,
                forkRequests,
                messages,
                runs,
                eventStore,
                branchPathService,
                sessionService,
                attachmentService,
                recoveryService,
                objectMapper);
        this.forkRequests = forkRequests;
        this.messages = messages;
        this.runs = runs;
        this.eventStore = eventStore;
        this.contextService = contextService;
        this.branchPathService = branchPathService;
        this.sessionService = sessionService;
        this.sessionParticipantService = sessionParticipantService;
        this.attachmentService = attachmentService;
        this.recoveryService = recoveryService;
        this.dbLockTimeout = dbLockTimeout;
        this.objectMapper = objectMapper;
        this.entityManager = entityManager;
    }
    public ForkResult fork(String sourceSessionId, String userId, String workspaceId,
                           String sourceBranchId, String anchorMessageId, String idempotencyKey) {
        String normalizedKey = SessionForkServiceSupport.normalizeIdempotencyKey(idempotencyKey);
        UUID sourceUuid = SessionForkServiceSupport.parseUuid(sourceSessionId, "sourceSessionId");
        UUID branchUuid = SessionForkServiceSupport.parseUuid(sourceBranchId, "sourceBranchId");
        UUID anchorUuid = SessionForkServiceSupport.parseUuid(anchorMessageId, "anchorMessageId");
        String requestHash = SessionForkServiceSupport.requestHash(sourceUuid, branchUuid, anchorUuid);
        SessionForkRequest prior = forkRequests.findBySourceSessionIdAndIdempotencyKey(
                sourceUuid, normalizedKey).orElse(null);
        if (prior != null && SessionForkRequest.COMPLETED.equals(prior.getState())) {
            ForkResult replay = support.replayChild(prior.getChildSessionId(), userId, workspaceId);
            if (!requestHash.equals(prior.getRequestHash())) {
                throw SessionForkServiceSupport.idempotencyConflict();
            }
            return replay;
        }
        sessionService.requireCurrent(sourceUuid.toString(), userId, workspaceId);
        if (prior != null) {
            if (!requestHash.equals(prior.getRequestHash())) {
                throw SessionForkServiceSupport.idempotencyConflict();
            }
            if (SessionForkRequest.COMPLETED.equals(prior.getState())) {
                return support.replayChild(prior.getChildSessionId(), userId, workspaceId);
            }
            if (SessionForkRequest.COPYING.equals(prior.getState())) {
                throw SessionForkServiceSupport.idempotencyInProgress();
            }
            if (SessionForkRequest.CLEANUP_PENDING.equals(prior.getState())
                    && !support.retryCleanup(prior.getChildSessionId())) {
                throw SessionForkServiceSupport.cleanupPending();
            }
        }
        RequestClaim claim;
        try {
            claim = newTransaction.execute(status -> reserveRequest(
                    sourceUuid, userId, workspaceId, branchUuid, anchorUuid, normalizedKey, requestHash));
        } catch (CannotAcquireLockException e) {
            throw new CpApiException(HttpStatus.CONFLICT, "FORK_REQUEST_IN_PROGRESS",
                    "The source Session is being changed; retry the fork request", e);
        }
        if (claim == null) {
            throw new IllegalStateException("Fork request reservation returned no result");
        }
        if (claim.kind() == ClaimKind.REPLAY) {
            return support.replayChild(claim.childSessionId(), userId, workspaceId);
        }
        if (claim.kind() == ClaimKind.IN_PROGRESS) {
            throw SessionForkServiceSupport.idempotencyInProgress();
        }
        if (claim.kind() == ClaimKind.CLEANUP_PENDING) {
            if (!support.retryCleanup(claim.childSessionId())) {
                throw SessionForkServiceSupport.cleanupPending();
            }
            try {
                claim = newTransaction.execute(status -> reserveRequest(
                        sourceUuid, userId, workspaceId, branchUuid, anchorUuid, normalizedKey, requestHash));
            } catch (CannotAcquireLockException e) {
                throw SessionForkServiceSupport.idempotencyInProgress();
            }
            if (claim == null) {
                throw new IllegalStateException("Fork retry reservation returned no result");
            }
            if (claim.kind() == ClaimKind.REPLAY) {
                return support.replayChild(claim.childSessionId(), userId, workspaceId);
            }
            if (claim.kind() == ClaimKind.IN_PROGRESS || claim.kind() == ClaimKind.CLEANUP_PENDING) {
                throw SessionForkServiceSupport.idempotencyInProgress();
            }
        }
        RequestClaim publishClaim = claim;
        try {
            Session child = newTransaction.execute(status -> {
                try {
                    return publishChild(publishClaim);
                } catch (RequestRowBusyException e) {
                    throw e;
                } catch (RuntimeException e) {
                    throw new ForkPublishFailure(e);
                }
            });
            if (child == null) {
                throw new IllegalStateException("Fork publication returned no child Session");
            }
            return new ForkResult(child, false);
        } catch (RequestRowBusyException e) {
            throw SessionForkServiceSupport.idempotencyInProgress();
        } catch (ForkPublishFailure e) {
            return support.failAndRecover(publishClaim, e.original(), userId, workspaceId);
        } catch (CannotAcquireLockException e) {
            return support.failAndRecover(publishClaim, e, userId, workspaceId);
        } catch (RuntimeException e) {
            return support.failAndRecover(publishClaim, e, userId, workspaceId);
        }
    }
    public int seedSpawnFork(Session source, Session child, String anchorMessageId,
                             String userId, String workspaceId) {
        if (!workspaceId.equals(source.getWorkspaceId())
                || !workspaceId.equals(child.getWorkspaceId())
                || !userId.equals(source.getUserId())
                || !userId.equals(child.getUserId())) {
            throw new CpApiException(HttpStatus.CONFLICT, "SPAWN_FORK_PROVENANCE_CONFLICT",
                    "Spawn fork source and child must share the same owner and workspace");
        }
        String resolvedAnchorId = anchorMessageId;
        if (resolvedAnchorId == null || resolvedAnchorId.isBlank()) {
            List<Message> sourceMessages = messages.findBySessionIdOrderByCreatedAtAsc(
                    source.getId().toString());
            if (sourceMessages.isEmpty()) {
                throw new CpApiException(HttpStatus.CONFLICT, "SPAWN_FORK_ANCHOR_MISSING",
                        "Spawn fork has no visible source message to anchor");
            }
            resolvedAnchorId = sourceMessages.getLast().getId().toString();
        }
        BranchPathService.AnchorResolution anchor = spawnForkAnchor(source, resolvedAnchorId);
        RequestClaim claim = new RequestClaim(ClaimKind.COPY, child.getId(), source.getId(),
                userId, workspaceId, anchor.branchId(), anchor.messageId(), anchor.runId(),
                anchor.cursor(), "spawn-fork");
        List<Message> sourceMessages = support.visibleSourceMessages(claim, source);
        String childRootBranchId = branchPathService.ensureRootBranchId(child.getId().toString());
        copyMessages(claim, source, child, childRootBranchId, sourceMessages);
        ObjectNode seed = contextService.buildForkSeed(
                source.getId().toString(), anchor.branchId(), anchor.cursor());
        seed.put("contextEpoch", UUID.randomUUID().toString());
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("source_session_id", source.getId().toString());
        payload.put("anchor_message_id", anchor.messageId());
        payload.set("summary_seed", seed);
        eventStore.append(child.getId().toString(), workspaceId, userId,
                "session.forked", payload, null, null);
        logger.info("[LIFECYCLE] service=cp event=spawn_context_forked childSessionId={} "
                        + "sourceSessionId={} messageCount={}",
                child.getId(), source.getId(), sourceMessages.size());
        return sourceMessages.size();
    }
    private BranchPathService.AnchorResolution spawnForkAnchor(Session source, String anchorMessageId) {
        Message anchor = messages.findById(UUID.fromString(anchorMessageId))
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                        "SPAWN_FORK_ANCHOR_NOT_FOUND", "Spawn fork anchor message not found"));
        if (!source.getId().toString().equals(anchor.getSessionId())
                || (anchor.getRole() != MessageRole.USER && anchor.getRole() != MessageRole.ASSISTANT)) {
            throw new CpApiException(HttpStatus.CONFLICT, "SPAWN_FORK_ANCHOR_INVALID",
                    "Spawn fork anchor must be a USER or ASSISTANT message of the source Session");
        }
        if (anchor.getRunId() == null || anchor.getRunId().isBlank()
                || anchor.getBranchId() == null || anchor.getBranchId().isBlank()) {
            throw new CpApiException(HttpStatus.CONFLICT, "SPAWN_FORK_ANCHOR_UNAVAILABLE",
                    "Spawn fork anchor has no trusted Run or branch");
        }
        BranchPathService.BranchVisibility visibility = branchPathService.resolveVisibility(
                source.getId().toString(), anchor.getBranchId());
        String expectedEvent = anchor.getRole() == MessageRole.USER
                ? "prompt.admitted" : "assistant.responded";
        ContextEvent anchorEvent = null;
        for (ContextEvent event : eventStore.read(source.getId().toString(), 0L, visibility)) {
            if (!expectedEvent.equals(event.getEventType())
                    || !anchor.getRunId().equals(event.getCorrelationId())
                    || !visibility.isVisible(event.getBranchId(), event.getSequence())) {
                continue;
            }
            if (anchorEvent == null || event.getSequence() > anchorEvent.getSequence()) {
                anchorEvent = event;
            }
        }
        if (anchorEvent == null) {
            throw new CpApiException(HttpStatus.CONFLICT, "SPAWN_FORK_ANCHOR_UNAVAILABLE",
                    "Spawn fork anchor has no visible admitted context event");
        }
        return new BranchPathService.AnchorResolution(anchor.getBranchId(), anchor.getId().toString(),
                anchor.getRunId(), anchorEvent.getSequence());
    }
    private RequestClaim reserveRequest(UUID sourceSessionId, String userId, String workspaceId,
                                        UUID sourceBranchId, UUID anchorMessageId,
                                        String idempotencyKey, String requestHash) {
        dbLockTimeout.apply();
        Session source = sessions.findByIdForUpdate(sourceSessionId)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, "SESSION_NOT_FOUND", "Session not found"));
        entityManager.refresh(source);
        if (source.isArchived() || !userId.equals(source.getUserId()) || !workspaceId.equals(source.getWorkspaceId())) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "SESSION_NOT_FOUND", "Session not found");
        }
        if (source.getDeleteRequestedAt() != null) {
            throw new CpApiException(HttpStatus.CONFLICT, "SESSION_DELETING",
                    "Session is being deleted");
        }
        UUID sourcePrimaryPrincipalId = sessionParticipantService.responderPrincipalIdFor(source.getId(), null);
        if (sourcePrimaryPrincipalId == null) {
            throw new CpApiException(HttpStatus.CONFLICT, "SESSION_PRINCIPAL_REQUIRED",
                    "A fork requires a stable AgentPrincipal on the source Session");
        }
        var existing = forkRequests.findBySourceSessionIdAndIdempotencyKeyForUpdate(
                sourceSessionId, idempotencyKey).orElse(null);
        if (existing != null) {
            if (!requestHash.equals(existing.getRequestHash())) {
                throw SessionForkServiceSupport.idempotencyConflict();
            }
            if (SessionForkRequest.COMPLETED.equals(existing.getState())) {
                return RequestClaim.replay(existing.getChildSessionId());
            }
            if (SessionForkRequest.COPYING.equals(existing.getState())) {
                return RequestClaim.inProgress(existing.getChildSessionId());
            }
            if (SessionForkRequest.CLEANUP_PENDING.equals(existing.getState())) {
                return RequestClaim.cleanupPending(existing.getChildSessionId());
            }
            if (!SessionForkRequest.RETRYABLE.equals(existing.getState())) {
                throw new IllegalStateException("Unknown fork request state " + existing.getState());
            }
            BranchPathService.AnchorResolution anchor = resolveAnchor(
                    sourceSessionId, workspaceId, sourceBranchId, anchorMessageId);
            existing.setState(SessionForkRequest.COPYING);
            existing.setLastErrorCode(null);
            forkRequests.saveAndFlush(existing);
            return RequestClaim.copy(existing.getChildSessionId(), sourceSessionId, userId, workspaceId,
                    sourceBranchId, anchor, requestHash);
        }
        BranchPathService.AnchorResolution anchor = resolveAnchor(
                sourceSessionId, workspaceId, sourceBranchId, anchorMessageId);
        UUID childSessionId = UUID.randomUUID();
        SessionForkRequest request = new SessionForkRequest(
                childSessionId, sourceSessionId, idempotencyKey, requestHash, childSessionId.toString());
        forkRequests.saveAndFlush(request);
        return RequestClaim.copy(childSessionId, sourceSessionId, userId, workspaceId,
                sourceBranchId, anchor, requestHash);
    }
    private BranchPathService.AnchorResolution resolveAnchor(UUID sourceSessionId, String workspaceId,
                                                             UUID sourceBranchId, UUID anchorMessageId) {
        BranchPathService.BranchVisibility visibility = branchPathService.resolveVisibility(
                sourceSessionId.toString(), sourceBranchId.toString());
        BranchPathService.AnchorResolution anchor = branchPathService.resolveAnchor(
                sourceSessionId.toString(), workspaceId, anchorMessageId.toString());
        if (!visibility.isVisible(anchor.branchId(), anchor.cursor())) {
            throw new CpApiException(HttpStatus.CONFLICT, "BRANCH_ANCHOR_INVALID",
                    "The anchor message is not visible on the selected source branch path");
        }
        return anchor;
    }
    private Session publishChild(RequestClaim claim) {
        dbLockTimeout.apply();
        SessionForkRequest request;
        try {
            request = forkRequests.findByChildSessionIdForUpdate(claim.childSessionId())
                    .orElseThrow(() -> new IllegalStateException("Reserved fork request disappeared"));
        } catch (CannotAcquireLockException e) {
            throw new RequestRowBusyException(e);
        }
        if (SessionForkRequest.COMPLETED.equals(request.getState())) {
            return sessionService.requireCurrent(claim.childSessionId().toString(), claim.userId(), claim.workspaceId());
        }
        if (!SessionForkRequest.COPYING.equals(request.getState())) {
            throw new CpApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_REQUEST_IN_PROGRESS",
                    "Fork request is not ready to publish");
        }
        if (!claim.requestHash().equals(request.getRequestHash())) {
            throw SessionForkServiceSupport.idempotencyConflict();
        }
        Session source = sessions.findById(claim.sourceSessionId())
                .filter(candidate -> !candidate.isArchived()
                        && claim.userId().equals(candidate.getUserId())
                        && claim.workspaceId().equals(candidate.getWorkspaceId()))
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, "SESSION_NOT_FOUND", "Session not found"));
        BranchPathService.AnchorResolution currentAnchor = resolveAnchor(
                claim.sourceSessionId(), claim.workspaceId(),
                UUID.fromString(claim.sourceBranchId()), UUID.fromString(claim.anchorMessageId()));
        if (currentAnchor.cursor() != claim.anchorCursor()
                || !currentAnchor.runId().equals(claim.anchorRunId())) {
            throw new CpApiException(HttpStatus.CONFLICT, "BRANCH_ANCHOR_UNAVAILABLE",
                    "The source anchor changed while the fork was being prepared");
        }
        List<Message> sourceMessages = support.visibleSourceMessages(claim, source);
        ObjectNode seed = contextService.buildForkSeed(
                claim.sourceSessionId().toString(), claim.sourceBranchId(), claim.anchorCursor());
        seed.put("contextEpoch", UUID.randomUUID().toString());
        Session child = sessionService.createForkSession(
                claim.sourceSessionId().toString(), claim.childSessionId(), claim.anchorRunId(),
                claim.userId(), claim.workspaceId());
        entityManager.refresh(child);
        String childSessionId = child.getId().toString();
        String childRootBranchId = branchPathService.ensureRootBranchId(childSessionId);
        copyMessages(claim, source, child, childRootBranchId, sourceMessages);
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("source_session_id", claim.sourceSessionId().toString());
        payload.put("anchor_message_id", claim.anchorMessageId());
        payload.set("summary_seed", seed);
        eventStore.append(childSessionId, claim.workspaceId(), claim.userId(),
                "session.forked", payload, null, null);
        request.setState(SessionForkRequest.COMPLETED);
        request.setLastErrorCode(null);
        forkRequests.save(request);
        logger.info("[LIFECYCLE] service=cp event=session_forked childSessionId={} sourceSessionId={} messageCount={}",
                childSessionId, claim.sourceSessionId(), sourceMessages.size());
        return child;
    }
    private void copyMessages(RequestClaim claim, Session source, Session child,
                              String childRootBranchId, List<Message> sourceMessages) {
        Map<UUID, List<FileStorageService.ChatAttachment>> sourceFilesByMessage = new HashMap<>();
        if (!sourceMessages.isEmpty()) {
            List<String> sourceMessageIds = sourceMessages.stream()
                    .map(message -> message.getId().toString())
                    .toList();
            for (FileStorageService.ChatAttachment sourceFile
                    : attachmentService.lockForForkCopy(sourceMessageIds)) {
                sourceFilesByMessage.computeIfAbsent(
                                sourceFile.messageId(), ignored -> new ArrayList<>())
                        .add(sourceFile);
            }
        }
        for (Message sourceMessage : sourceMessages) {
            Message childMessage = new Message(child.getId().toString(), sourceMessage.getRole(),
                    sourceMessage.getContent());
            childMessage.setRunId(sourceMessage.getRunId());
            childMessage.setBranchId(childRootBranchId);
            childMessage.setToolCalls(sourceMessage.getToolCalls());
            childMessage.setReasoning(sourceMessage.getReasoning());
            childMessage = messages.saveAndFlush(childMessage);
            childMessage.setAttachments(support.copyAttachments(sourceMessage, childMessage, claim,
                    sourceFilesByMessage.getOrDefault(sourceMessage.getId(), List.of())));
            messages.save(childMessage);
        }
    }
    public record ForkResult(Session session, boolean replayed) { }
    private enum ClaimKind {
        COPY,
        REPLAY,
        IN_PROGRESS,
        CLEANUP_PENDING
    }
    record RequestClaim(ClaimKind kind, UUID childSessionId, UUID sourceSessionId,
                                String userId, String workspaceId, String sourceBranchId,
                                String anchorMessageId, String anchorRunId, long anchorCursor,
                                String requestHash) {
        private static RequestClaim copy(UUID childSessionId, UUID sourceSessionId, String userId,
                                         String workspaceId, UUID sourceBranchId,
                                         BranchPathService.AnchorResolution anchor,
                                         String requestHash) {
            return new RequestClaim(ClaimKind.COPY, childSessionId, sourceSessionId, userId, workspaceId,
                    sourceBranchId.toString(), anchor.messageId(), anchor.runId(), anchor.cursor(), requestHash);
        }
        private static RequestClaim replay(UUID childSessionId) {
            return new RequestClaim(ClaimKind.REPLAY, childSessionId, null, null, null,
                    null, null, null, 0L, null);
        }
        private static RequestClaim inProgress(UUID childSessionId) {
            return new RequestClaim(ClaimKind.IN_PROGRESS, childSessionId, null, null, null,
                    null, null, null, 0L, null);
        }
        private static RequestClaim cleanupPending(UUID childSessionId) {
            return new RequestClaim(ClaimKind.CLEANUP_PENDING, childSessionId, null, null, null,
                    null, null, null, 0L, null);
        }
    }
    private static final class RequestRowBusyException extends RuntimeException {
        private RequestRowBusyException(Throwable cause) {
            super(cause);
        }
    }
    private static final class ForkPublishFailure extends RuntimeException {
        private final RuntimeException original;
        private ForkPublishFailure(RuntimeException original) {
            super(original);
            this.original = original;
        }
        private RuntimeException original() {
            return original;
        }
    }
}
