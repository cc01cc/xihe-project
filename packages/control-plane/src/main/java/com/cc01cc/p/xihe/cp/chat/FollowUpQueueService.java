package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.DbLockTimeout;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.entity.SessionFollowUpItem;
import com.cc01cc.p.xihe.cp.files.FileStorageService;
import com.cc01cc.p.xihe.cp.files.FileBindingService;
import com.cc01cc.p.xihe.cp.files.dto.AttachmentInfo;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionFollowUpItemRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.chat.service.BranchPathService;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

@Service
public class FollowUpQueueService {
    static final Logger logger = LoggerFactory.getLogger(FollowUpQueueService.class);
    public static final int CAPACITY_LIMIT = 5;
    static final int MAX_ADMISSION_RETRIES = 1;
    private static final String PAUSE_STALE_ANCHOR = "anchor_unavailable";
    static final long LEASE_RECHECK_MARGIN_MILLIS = 50;
    private static final Set<String> SUCCESS_TRIGGER_STATUSES = Set.of("succeeded", "partial", "failed");
    private static final Set<String> TERMINAL_STATUSES = Set.of(
            "succeeded", "partial", "failed", "cancelled", "ambiguous");
    private final SessionRepository sessions;
    private FollowUpQueueServiceSupport support;
    private final SessionFollowUpItemRepository items;
    private final ChatRunRepository runs;
    private final FileStorageService files;
    private final FileBindingService fileBindings;
    private final BranchPathService branches;
    private final DbLockTimeout lockTimeout;
    private final ObjectMapper mapper;
    private final EntityManager entityManager;
    private final ApplicationEventPublisher events;
    private final TaskScheduler taskScheduler;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<com.cc01cc.p.xihe.cp.chat.service.SessionGrantService>
            sessionGrantService;
    public FollowUpQueueService(SessionRepository sessions,
                                SessionFollowUpItemRepository items,
                                ChatRunRepository runs,
                                FileStorageService files,
                                FileBindingService fileBindings,
                                BranchPathService branches,
                                 DbLockTimeout lockTimeout,
                                 ObjectMapper mapper,
                                 EntityManager entityManager,
                                 ApplicationEventPublisher events,
                                 TaskScheduler taskScheduler) {
        this.sessions = sessions;
        this.support = new FollowUpQueueServiceSupport(
                this,
                items,
                runs,
                files,
                fileBindings,
                branches,
                mapper,
                events,
                taskScheduler);
        this.items = items;
        this.runs = runs;
        this.files = files;
        this.fileBindings = fileBindings;
        this.branches = branches;
        this.lockTimeout = lockTimeout;
        this.mapper = mapper;
        this.entityManager = entityManager;
        this.events = events;
        this.taskScheduler = taskScheduler;
    }
    @Order(Ordered.LOWEST_PRECEDENCE)
    @EventListener(ApplicationReadyEvent.class)
    @Transactional
    public void recoverQueueOnStartup(ApplicationReadyEvent event) {
        int pausedMissingChildren = 0;
        for (String sessionId : items.findDistinctSessionsWithMissingAdmittedChild()) {
            lockTimeout.apply();
            Session session = sessions.findByIdForUpdate(FollowUpQueueServiceSupport.parseUuid(sessionId, "sessionId")).orElse(null);
            if (session == null) {
                continue;
            }
            entityManager.refresh(session);
            if (session.isArchived() || session.getDeleteRequestedAt() != null) {
                continue;
            }
            List<SessionFollowUpItem> missing = items.findAdmittedItemsWithMissingChildForUpdate(sessionId);
            if (missing.isEmpty()) {
                continue;
            }
            long firstMissingSequence = missing.getFirst().getQueueSequence();
            List<SessionFollowUpItem> queue = support.outstanding(sessionId);
            for (SessionFollowUpItem item : queue) {
                if (item.getQueueSequence() < firstMissingSequence
                        || (!SessionFollowUpItem.STATUS_ADMITTED.equals(item.getStatus())
                            && !SessionFollowUpItem.STATUS_QUEUED.equals(item.getStatus())
                            && !SessionFollowUpItem.STATUS_PAUSED.equals(item.getStatus()))) {
                    continue;
                }
                item.setStatus(SessionFollowUpItem.STATUS_PAUSED);
                item.setPauseReason(SessionFollowUpItem.PAUSE_CHILD_MISSING);
                item.setPauseRunId(null);
            }
            items.saveAll(queue);
            pausedMissingChildren += missing.size();
        }
        List<String> queuedHeads = items.findDistinctQueuedHeadSessionIds(
                SessionFollowUpItemRepository.OUTSTANDING_STATUSES);
        queuedHeads.forEach(sessionId -> publishAfterCommit(new FollowUpQueueWakeupEvent(sessionId)));
        logger.info("[LIFECYCLE] service=cp event=follow_up_queue_recovery_completed "
                        + "pausedMissingChildren={} queuedHeadSessions={} readyEvent={}",
                pausedMissingChildren, queuedHeads.size(), event.getClass().getSimpleName());
    }
    @Transactional
    public EnqueueResult enqueue(String sessionId, String userId, String workspaceId,
                                 String idempotencyKey, FollowUpCreateRequest request) {
        Session session = lockAuthorizedSession(sessionId, userId, workspaceId);
        FollowUpQueueServiceSupport.validateIdempotencyKey(idempotencyKey);
        boolean unboundProvider = session.getProviderConnectionId() == null;
        Map<String, Integer> timeouts = FollowUpQueueServiceSupport.validateRequest(request, unboundProvider);
        String effectiveWorkspaceId = session.getWorkspaceId();
        var grants = sessionGrantService == null ? null : sessionGrantService.getIfAvailable();
        String toolMode = grants == null
                ? (effectiveWorkspaceId == null || effectiveWorkspaceId.isBlank() ? "none" : "workspace")
                : grants.effectiveToolMode(sessionId, userId, effectiveWorkspaceId).mode();
        String hash = support.requestHash(sessionId, request, timeouts, unboundProvider, toolMode);
        SessionFollowUpItem previous = items.findBySessionIdAndIdempotencyKey(sessionId, idempotencyKey)
                .orElse(null);
        if (previous != null) {
            if (!hash.equals(previous.getRequestHash())) {
                throw FollowUpQueueServiceSupport.conflict("IDEMPOTENCY_KEY_REUSED", "Idempotency-Key was used for a different request");
            }
            return new EnqueueResult(support.snapshotLocked(sessionId), true);
        }
        List<SessionFollowUpItem> outstanding = support.outstanding(sessionId);
        boolean activeRun = runs.existsBySessionIdAndStatusIn(sessionId, ChatRunRepository.ACTIVE_LEASE_STATUSES);
        if (outstanding.isEmpty() && !activeRun) {
            throw FollowUpQueueServiceSupport.conflict("FOLLOW_UP_NOT_AVAILABLE", "Follow-up requires an active Run or outstanding queue");
        }
        if (outstanding.size() >= CAPACITY_LIMIT) {
            throw FollowUpQueueServiceSupport.conflict("FOLLOW_UP_QUEUE_FULL", "Session Follow-up queue is full");
        }
        String branchId = support.canonicalBranchId(sessionId, request.branchId());
        List<FileStorageService.ChatAttachment> attachments = support.validateAttachmentOwnership(
                session, request.attachments(), false);
        SessionFollowUpItem item = SessionFollowUpItem.create();
        item.setId(UUID.randomUUID());
        item.setSessionId(sessionId);
        item.setQueueSequence(items.findMaxQueueSequence(sessionId) + 1);
        item.setIdempotencyKey(idempotencyKey);
        item.setRequestHash(hash);
        item.setContent(request.content());
        item.setAttachmentRefs(support.attachmentRefs(attachments));
        item.setBranchId(UUID.fromString(branchId));
        item.setToolMode(toolMode);
        item.setToolTimeouts(mapper.valueToTree(timeouts));
        item.setProvider(unboundProvider ? request.provider() : null);
        item.setModel(unboundProvider ? request.model() : null);
        ChatRun anchor = runs.findFirstBySessionIdOrderByCreatedAtDescIdDesc(sessionId).orElse(null);
        item.setAnchorRunId(anchor == null ? null : anchor.getId());
        item.setStatus(SessionFollowUpItem.STATUS_QUEUED);
        items.saveAndFlush(item);
        publishAfterCommit(new FollowUpQueueWakeupEvent(sessionId));
        return new EnqueueResult(support.snapshotLocked(sessionId), false);
    }
    @Transactional(readOnly = true)
    public FollowUpQueueSnapshot snapshot(String sessionId, String userId, String workspaceId) {
        requireAuthorizedSession(sessionId, userId, workspaceId);
        return support.snapshotLocked(sessionId);
    }
    @Transactional
    public FollowUpQueueSnapshot withdraw(String sessionId, String userId, String workspaceId, UUID itemId) {
        lockAuthorizedSession(sessionId, userId, workspaceId);
        SessionFollowUpItem item = items.findBySessionIdAndIdForUpdate(sessionId, itemId)
                .orElseThrow(() -> FollowUpQueueServiceSupport.notFound("FOLLOW_UP_NOT_FOUND", "Follow-up item not found"));
        if (SessionFollowUpItem.STATUS_WITHDRAWN.equals(item.getStatus())) {
            return support.snapshotLocked(sessionId);
        }
        if (SessionFollowUpItem.STATUS_ADMITTED.equals(item.getStatus()) || item.getChildRunId() != null) {
            throw FollowUpQueueServiceSupport.conflict("FOLLOW_UP_ALREADY_ADMITTED", "An admitted Follow-up cannot be withdrawn");
        }
        if (!SessionFollowUpItem.STATUS_QUEUED.equals(item.getStatus())
                && !SessionFollowUpItem.STATUS_PAUSED.equals(item.getStatus())) {
            throw FollowUpQueueServiceSupport.conflict("FOLLOW_UP_NOT_WITHDRAWABLE", "Follow-up item is no longer withdrawable");
        }
        FollowUpQueueServiceSupport.withdrawRow(item);
        items.save(item);
        publishAfterCommit(new FollowUpQueueWakeupEvent(sessionId));
        return support.snapshotLocked(sessionId);
    }
    @Transactional
    public ContinueResult continueQueue(String sessionId, String userId, String workspaceId) {
        lockAuthorizedSession(sessionId, userId, workspaceId);
        List<SessionFollowUpItem> outstanding = support.outstanding(sessionId);
        boolean changed = false;
        for (SessionFollowUpItem item : outstanding) {
            if (!SessionFollowUpItem.STATUS_PAUSED.equals(item.getStatus())) {
                continue;
            }
            boolean childWasAdmitted = item.getChildRunId() != null
                    || SessionFollowUpItem.PAUSE_CHILD_MISSING.equals(item.getPauseReason());
            item.setPauseReason(null);
            item.setPauseRunId(null);
            if (childWasAdmitted) {
                item.setStatus(SessionFollowUpItem.STATUS_COMPLETED);
                item.setCompletedAt(Instant.now());
            } else {
                item.setStatus(SessionFollowUpItem.STATUS_QUEUED);
                item.setPauseReason("continued_after_terminal");
            }
            changed = true;
        }
        if (changed) {
            items.saveAll(outstanding);
            publishAfterCommit(new FollowUpQueueWakeupEvent(sessionId));
        }
        return new ContinueResult(support.snapshotLocked(sessionId), changed);
    }
    @Transactional
    public FollowUpQueueSnapshot settleTerminal(String sessionId, String runId, String status) {
        UUID runUuid = FollowUpQueueServiceSupport.parseUuid(runId, "runId");
        Session session = lockSession(sessionId);
        ChatRun run = runs.findByIdForUpdate(runUuid).orElse(null);
        if (run == null || !sessionId.equals(run.getSessionId()) || !TERMINAL_STATUSES.contains(status)) {
            return support.snapshotLocked(sessionId);
        }
        entityManager.refresh(run);
        if (!status.equals(run.getStatus())) {
            return support.snapshotLocked(sessionId);
        }
        List<SessionFollowUpItem> outstanding = support.outstanding(sessionId);
        SessionFollowUpItem consumedChild = outstanding.stream()
                .filter(item -> runUuid.equals(item.getChildRunId())
                        && SessionFollowUpItem.STATUS_ADMITTED.equals(item.getStatus()))
                .findFirst().orElse(null);
        if ("cancelled".equals(status) || "ambiguous".equals(status)) {
            String reason = consumedChild == null
                    ? ("cancelled".equals(status) ? SessionFollowUpItem.PAUSE_PARENT_CANCELLED
                            : SessionFollowUpItem.PAUSE_PARENT_AMBIGUOUS)
                    : ("cancelled".equals(status) ? SessionFollowUpItem.PAUSE_CHILD_CANCELLED
                            : SessionFollowUpItem.PAUSE_CHILD_AMBIGUOUS);
            for (SessionFollowUpItem item : outstanding) {
                if (SessionFollowUpItem.STATUS_ADMITTED.equals(item.getStatus())
                        && !item.equals(consumedChild)) {
                    continue;
                }
                item.setStatus(SessionFollowUpItem.STATUS_PAUSED);
                item.setPauseReason(reason);
                item.setPauseRunId(runUuid);
            }
            items.saveAll(outstanding);
            return support.snapshotLocked(sessionId);
        }
        if (consumedChild != null) {
            consumedChild.setStatus(SessionFollowUpItem.STATUS_COMPLETED);
            consumedChild.setCompletedAt(Instant.now());
        }
        SessionFollowUpItem next = outstanding.stream()
                .filter(item -> !item.equals(consumedChild)
                        && (SessionFollowUpItem.STATUS_QUEUED.equals(item.getStatus())
                            || SessionFollowUpItem.STATUS_PAUSED.equals(item.getStatus())))
                .findFirst().orElse(null);
        if (next != null && SUCCESS_TRIGGER_STATUSES.contains(status)) {
            next.setAnchorRunId(runUuid);
            next.setPauseReason(null);
            next.setPauseRunId(null);
        }
        items.saveAll(outstanding);
        return support.snapshotLocked(sessionId);
    }
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public AdmissionResult admitHead(String sessionId, Function<AdmissionContext, ChildAdmission> admission) {
        Session session = lockSession(sessionId);
        List<SessionFollowUpItem> outstanding = support.outstanding(sessionId);
        SessionFollowUpItem head = outstanding.isEmpty() ? null : outstanding.getFirst();
        if (head == null || !SessionFollowUpItem.STATUS_QUEUED.equals(head.getStatus())) {
            return new AdmissionResult(false, null, null, support.snapshotLocked(sessionId));
        }
        if (outstanding.size() > 1 && outstanding.get(1).getQueueSequence() < head.getQueueSequence()) {
            throw new IllegalStateException("Follow-up FIFO ordering invariant was violated");
        }
        String blocked = headIneligibility(head);
        if (blocked != null) {
            if ("anchor_not_terminal".equals(blocked)) {
                return new AdmissionResult(false, null, blocked, support.snapshotLocked(sessionId));
            }
            pauseQueue(outstanding, head.getAnchorRunId(), blocked);
            return new AdmissionResult(false, null, blocked, support.snapshotLocked(sessionId));
        }
        AdmissionAttachments attachments;
        try {
            attachments = revalidateAttachmentsForAdmission(session, head);
            branches.resolveVisibility(sessionId, head.getBranchId().toString());
        } catch (CpApiException staleReference) {
            String reason = staleReference.getCode() != null && staleReference.getCode().startsWith("BRANCH_")
                    ? SessionFollowUpItem.PAUSE_BRANCH_UNAVAILABLE
                    : SessionFollowUpItem.PAUSE_ATTACHMENT_UNAVAILABLE;
            pauseQueue(outstanding, head.getAnchorRunId(), reason);
            return new AdmissionResult(false, null, reason, support.snapshotLocked(sessionId));
        }
        ChildAdmission created = admission.apply(new AdmissionContext(session, head, attachments));
        if (created == null || created.runId() == null || created.messageId() == null) {
            throw new IllegalStateException("Chat admission callback returned incomplete durable identifiers");
        }
        Map<String, Integer> timeouts = mapper.convertValue(
                head.getToolTimeouts(), new TypeReference<Map<String, Integer>>() {});
        head.setStatus(SessionFollowUpItem.STATUS_ADMITTED);
        head.setChildRunId(created.runId());
        head.setChildMessageId(created.messageId());
        head.setAdmittedAt(Instant.now());
        head.setPauseReason(null);
        head.setPauseRunId(null);
        head.setContent(null);
        head.setAttachmentRefs(mapper.createArrayNode());
        head.setToolTimeouts(mapper.createObjectNode());
        items.saveAndFlush(head);
        publishAfterCommit(new FollowUpChildAdmittedEvent(
                sessionId, head.getId(), created.runId().toString(), timeouts));
        return new AdmissionResult(true, created.runId(), null, support.snapshotLocked(sessionId));
    }
    @Transactional(readOnly = true)
    public AdmissionAttachments revalidateAttachmentsForAdmission(String sessionId, String userId,
                                                                  String workspaceId, UUID itemId) {
        Session session = requireAuthorizedSession(sessionId, userId, workspaceId);
        SessionFollowUpItem item = items.findBySessionIdAndIdForUpdate(sessionId, itemId)
                .orElseThrow(() -> FollowUpQueueServiceSupport.notFound("FOLLOW_UP_NOT_FOUND", "Follow-up item not found"));
        return revalidateAttachmentsForAdmission(session, item);
    }
    private AdmissionAttachments revalidateAttachmentsForAdmission(Session session, SessionFollowUpItem item) {
        List<String> ids = FollowUpQueueServiceSupport.attachmentIds(item.getAttachmentRefs());
        List<FileStorageService.ChatAttachment> attached =
                support.validateAttachmentOwnership(session, ids, true);
        return new AdmissionAttachments(List.copyOf(ids), List.copyOf(attached), support.attachmentInfos(item.getAttachmentRefs()));
    }
    private String headIneligibility(SessionFollowUpItem head) {
        if (head.getAnchorRunId() == null) {
            return PAUSE_STALE_ANCHOR;
        }
        ChatRun anchor = runs.findById(head.getAnchorRunId()).orElse(null);
        if (anchor == null || !head.getSessionId().equals(anchor.getSessionId())) {
            return PAUSE_STALE_ANCHOR;
        }
        boolean explicitlyContinued = "continued_after_terminal".equals(head.getPauseReason());
        if ("cancelled".equals(anchor.getStatus())) {
            return explicitlyContinued ? null : SessionFollowUpItem.PAUSE_PARENT_CANCELLED;
        }
        if ("ambiguous".equals(anchor.getStatus())) {
            return explicitlyContinued ? null : SessionFollowUpItem.PAUSE_PARENT_AMBIGUOUS;
        }
        if (!SUCCESS_TRIGGER_STATUSES.contains(anchor.getStatus())) {
            return "anchor_not_terminal";
        }
        return null;
    }
    private void pauseQueue(List<SessionFollowUpItem> queue, UUID pauseRunId, String reason) {
        for (SessionFollowUpItem item : queue) {
            if (SessionFollowUpItem.STATUS_ADMITTED.equals(item.getStatus()) && item.getChildRunId() != null) {
                continue;
            }
            item.setStatus(SessionFollowUpItem.STATUS_PAUSED);
            item.setPauseRunId(pauseRunId);
            item.setPauseReason(reason);
        }
        items.saveAll(queue);
    }
    private Session lockAuthorizedSession(String sessionId, String userId, String workspaceId) {
        requireTenant(userId, workspaceId);
        Session session = lockSession(sessionId);
        if (!userId.equals(session.getUserId()) || !workspaceId.equals(session.getWorkspaceId())
                || session.isArchived()) {
            throw FollowUpQueueServiceSupport.notFound("SESSION_NOT_FOUND", "Session not found");
        }
        if (session.getDeleteRequestedAt() != null) {
            throw FollowUpQueueServiceSupport.conflict("SESSION_DELETING", "Session is being deleted");
        }
        return session;
    }
    private Session requireAuthorizedSession(String sessionId, String userId, String workspaceId) {
        requireTenant(userId, workspaceId);
        UUID sessionUuid = FollowUpQueueServiceSupport.parseUuid(sessionId, "sessionId");
        Session session = sessions.findById(sessionUuid)
                .filter(row -> userId.equals(row.getUserId()) && workspaceId.equals(row.getWorkspaceId())
                        && !row.isArchived() && row.getDeleteRequestedAt() == null)
                .orElseThrow(() -> FollowUpQueueServiceSupport.notFound("SESSION_NOT_FOUND", "Session not found"));
        return session;
    }
    private Session lockSession(String sessionId) {
        lockTimeout.apply();
        Session session = sessions.findByIdForUpdate(FollowUpQueueServiceSupport.parseUuid(sessionId, "sessionId"))
                .orElseThrow(() -> FollowUpQueueServiceSupport.notFound("SESSION_NOT_FOUND", "Session not found"));
        entityManager.refresh(session);
        if (session.isArchived()) {
            throw FollowUpQueueServiceSupport.notFound("SESSION_NOT_FOUND", "Session not found");
        }
        if (session.getDeleteRequestedAt() != null) {
            throw FollowUpQueueServiceSupport.conflict("SESSION_DELETING", "Session is being deleted");
        }
        return session;
    }
    private static void requireTenant(String userId, String workspaceId) {
        if (userId == null || workspaceId == null
                || !userId.equals(TenantContext.getUserId())
                || !workspaceId.equals(TenantContext.getWorkspaceId())) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "SESSION_NOT_FOUND", "Session not found");
        }
    }
    void publishAfterCommit(Object event) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            support.publishEventOrDeferWake(event);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                support.publishEventOrDeferWake(event);
            }
        });
    }
    void scheduleAdmissionRetry(FollowUpQueueWakeupEvent failedEvent) {
        if (failedEvent.retryAttempt() >= MAX_ADMISSION_RETRIES) {
            logger.error("[LIFECYCLE] service=cp event=follow_up_admission_retry_exhausted "
                            + "sessionId={} retryAttempt={}",
                    failedEvent.sessionId(), failedEvent.retryAttempt());
            return;
        }
        FollowUpQueueWakeupEvent retry = new FollowUpQueueWakeupEvent(
                failedEvent.sessionId(), failedEvent.retryAttempt() + 1);
        Instant retryAt = Instant.now().plusMillis(LEASE_RECHECK_MARGIN_MILLIS);
        try {
            var scheduled = taskScheduler.schedule(() -> events.publishEvent(retry), retryAt);
            if (scheduled == null) {
                throw new IllegalStateException("Task scheduler rejected Follow-up admission retry");
            }
            logger.warn("[LIFECYCLE] service=cp event=follow_up_admission_retry_scheduled "
                            + "sessionId={} retryAttempt={} retryAt={}",
                    failedEvent.sessionId(), retry.retryAttempt(), retryAt);
        } catch (RuntimeException e) {
            logger.error("[LIFECYCLE] service=cp event=follow_up_admission_retry_schedule_failed "
                            + "sessionId={} retryAttempt={} retryAt={}",
                    failedEvent.sessionId(), retry.retryAttempt(), retryAt, e);
            try {
                events.publishEvent(retry);
            } catch (RuntimeException fallbackFailure) {
                logger.error("[LIFECYCLE] service=cp event=follow_up_admission_retry_fallback_failed "
                                + "sessionId={} retryAttempt={}",
                        failedEvent.sessionId(), retry.retryAttempt(), fallbackFailure);
            }
        }
    }
    public record AdmissionAttachments(
            List<String> fileIds,
            List<FileStorageService.ChatAttachment> files,
            List<AttachmentInfo> references) {}
    public record AdmissionContext(Session session, SessionFollowUpItem item, AdmissionAttachments attachments) {}
    public record ChildAdmission(UUID runId, UUID messageId) {}
    public record AdmissionResult(boolean admitted, UUID childRunId, String blockedReason,
                                  FollowUpQueueSnapshot snapshot) {}
    public record EnqueueResult(FollowUpQueueSnapshot snapshot, boolean replayed) {}
    public record ContinueResult(FollowUpQueueSnapshot snapshot, boolean changed) {}
}
