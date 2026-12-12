package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Message;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.entity.SessionForkRequest;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.MessageRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionForkRequestRepository;
import com.cc01cc.p.xihe.cp.chat.service.BranchPathService;
import com.cc01cc.p.xihe.cp.chat.service.SessionService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.context.entity.ContextEvent;
import com.cc01cc.p.xihe.cp.context.service.EventStoreService;
import com.cc01cc.p.xihe.cp.files.ChatAttachmentService;
import com.cc01cc.p.xihe.cp.files.FileStorageService;
import com.cc01cc.p.xihe.cp.files.SessionForkRecoveryService;
import com.cc01cc.p.xihe.cp.files.dto.AttachmentInfo;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.http.HttpStatus;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Extracted helpers. */
final class SessionForkServiceSupport {
    private static final Logger logger = LoggerFactory.getLogger(SessionForkService.class);
    private final SessionForkService owner;
    private final SessionForkRequestRepository forkRequests;
    private final MessageRepository messages;
    private final ChatRunRepository runs;
    private final EventStoreService eventStore;
    private final BranchPathService branchPathService;
    private final SessionService sessionService;
    private final ChatAttachmentService attachmentService;
    private final SessionForkRecoveryService recoveryService;
    private final ObjectMapper objectMapper;

    SessionForkServiceSupport(SessionForkService owner, SessionForkRequestRepository forkRequests,
                              MessageRepository messages, ChatRunRepository runs,
                              EventStoreService eventStore, BranchPathService branchPathService,
                              SessionService sessionService, ChatAttachmentService attachmentService,
                              SessionForkRecoveryService recoveryService, ObjectMapper objectMapper) {
        this.owner = owner;
        this.forkRequests = forkRequests;
        this.messages = messages;
        this.runs = runs;
        this.eventStore = eventStore;
        this.branchPathService = branchPathService;
        this.sessionService = sessionService;
        this.attachmentService = attachmentService;
        this.recoveryService = recoveryService;
        this.objectMapper = objectMapper;
    }
    List<Message> visibleSourceMessages(SessionForkService.RequestClaim claim, Session source) {
        BranchPathService.BranchVisibility visibility = branchPathService.resolveVisibility(
                claim.sourceSessionId().toString(), claim.sourceBranchId());
        Map<Long, UUID> messageIdBySequence = new TreeMap<>();
        Map<UUID, ChatRun> runCache = new HashMap<>();
        List<ContextEvent> pathEvents = eventStore.read(claim.sourceSessionId().toString(), 0L, visibility);
        for (ContextEvent event : pathEvents) {
            if (event.getSequence() > claim.anchorCursor() || event.getCorrelationId() == null
                    || event.getCorrelationId().isBlank()) {
                continue;
            }
            if (!"prompt.admitted".equals(event.getEventType())
                    && !"assistant.responded".equals(event.getEventType())) {
                continue;
            }
            UUID runId = UUID.fromString(event.getCorrelationId());
            ChatRun run = runCache.computeIfAbsent(runId, id -> runs.findById(id)
                    .orElseThrow(() -> new CpApiException(HttpStatus.CONFLICT,
                            "BRANCH_ANCHOR_UNAVAILABLE", "A visible context event has no durable Run")));
            if (!claim.sourceSessionId().toString().equals(run.getSessionId())
                    || !Objects.equals(runId.toString(), event.getCorrelationId())
                    || !Objects.equals(run.getBranchId(), event.getBranchId())) {
                throw new CpApiException(HttpStatus.CONFLICT, "BRANCH_ANCHOR_UNAVAILABLE",
                        "A visible context event does not match its durable Run branch");
            }
            String messageId = "prompt.admitted".equals(event.getEventType())
                    ? run.getUserMessageId() : run.getAssistantMessageId();
            if (messageId == null || messageId.isBlank()) {
                throw new CpApiException(HttpStatus.CONFLICT, "BRANCH_ANCHOR_UNAVAILABLE",
                        "A visible prompt/assistant event has no durable Message row");
            }
            messageIdBySequence.put(event.getSequence(), UUID.fromString(messageId));
        }
        Map<UUID, Message> messagesById = new HashMap<>();
        for (Message message : messages.findBySessionIdOrderByCreatedAtAsc(claim.sourceSessionId().toString())) {
            messagesById.put(message.getId(), message);
        }
        List<Message> visible = new ArrayList<>();
        if (Session.KIND_FORK.equals(source.getKind()) && hasChildSeed(pathEvents)) {
            String rootBranchId = branchPathService.resolvePath(
                    claim.sourceSessionId().toString(), claim.sourceBranchId());
            for (Message message : messagesById.values()) {
                if (!rootBranchId.equals(message.getBranchId())) {
                    continue;
                }
                if (message.getRunId() == null || message.getRunId().isBlank()) {
                    visible.add(message);
                    continue;
                }
                ChatRun messageRun;
                try {
                    messageRun = runs.findById(UUID.fromString(message.getRunId())).orElse(null);
                } catch (IllegalArgumentException invalidRunId) {
                    messageRun = null;
                }
                if (messageRun == null || !claim.sourceSessionId().toString().equals(messageRun.getSessionId())) {
                    visible.add(message);
                }
            }
            visible.sort(java.util.Comparator.comparing(Message::getCreatedAt)
                    .thenComparing(Message::getId));
        }
        for (Map.Entry<Long, UUID> entry : messageIdBySequence.entrySet()) {
            Message message = messagesById.get(entry.getValue());
            if (message == null
                    || !claim.sourceSessionId().toString().equals(message.getSessionId())) {
                throw new CpApiException(HttpStatus.CONFLICT, "BRANCH_ANCHOR_UNAVAILABLE",
                        "A visible context message is missing from the source Session");
            }
            if (message.getRunId() == null) {
                throw new CpApiException(HttpStatus.CONFLICT, "BRANCH_ANCHOR_UNAVAILABLE",
                        "A visible Message has no durable Run");
            }
            ChatRun run = runCache.get(UUID.fromString(message.getRunId()));
            if (run == null || !Objects.equals(message.getBranchId(), run.getBranchId())) {
                throw new CpApiException(HttpStatus.CONFLICT, "BRANCH_ANCHOR_UNAVAILABLE",
                        "A visible Message does not match its Run branch");
            }
            visible.add(message);
        }
        return visible;
    }
    boolean hasChildSeed(List<ContextEvent> events) {
        for (ContextEvent event : events) {
            if (!"session.forked".equals(event.getEventType())) {
                continue;
            }
            try {
                JsonNode payload = objectMapper.readTree(event.getPayload());
                if (payload.path("summary_seed").isObject()) {
                    return true;
                }
            } catch (JacksonException e) {
                throw new IllegalStateException("Fork lineage event payload is invalid", e);
            }
        }
        return false;
    }
    String copyAttachments(Message sourceMessage, Message childMessage, SessionForkService.RequestClaim claim,
                                   List<FileStorageService.ChatAttachment> sourceFiles) {
        if (sourceFiles.isEmpty()) {
            if (sourceMessage.getAttachments() != null && !sourceMessage.getAttachments().isBlank()) {
                try {
                    List<AttachmentInfo> metadata = objectMapper.readValue(sourceMessage.getAttachments(),
                            new TypeReference<>() { });
                    if (!metadata.isEmpty()) {
                        throw new CpApiException(HttpStatus.CONFLICT, "FORK_SOURCE_ATTACHMENT_CHANGED",
                                "A source attachment is missing its durable File row");
                    }
                } catch (JacksonException e) {
                    throw new CpApiException(HttpStatus.CONFLICT, "FORK_SOURCE_ATTACHMENT_CHANGED",
                            "Source attachment metadata is invalid", e);
                }
            }
            return sourceMessage.getAttachments();
        }
        List<AttachmentInfo> childAttachments = new ArrayList<>();
        for (FileStorageService.ChatAttachment sourceFile : sourceFiles) {
            FileStorageService.ChatAttachment childFile = attachmentService.copyForFork(
                    sourceFile.fileId(), claim.sourceSessionId().toString(),
                    sourceMessage.getId().toString(),
                    claim.childSessionId().toString(), childMessage.getId().toString(),
                    claim.userId(), claim.workspaceId());
            childAttachments.add(new AttachmentInfo(
                    childFile.fileId().toString(),
                    childFile.content().file().filename(),
                    childFile.content().mimeType(),
                    childFile.content().sizeBytes(),
                    "/api/v1/files/" + childFile.fileId()));
        }
        try {
            return objectMapper.writeValueAsString(childAttachments);
        } catch (JacksonException e) {
            throw new IllegalStateException("Failed to serialize copied fork attachments", e);
        }
    }
    boolean retryCleanup(UUID childSessionId) {
        try {
            return recoveryService.retryCleanup(childSessionId);
        } catch (CannotAcquireLockException e) {
            return false;
        }
    }
    boolean cleanupAfterFailure(UUID childSessionId, RuntimeException failure) {
        boolean cleaned = retryCleanup(childSessionId);
        SessionForkRequest request = forkRequests.findById(childSessionId).orElse(null);
        if (request != null && SessionForkRequest.COMPLETED.equals(request.getState())) {
            return true;
        }
        if (!cleaned) {
            SessionForkService.logger.error("[LIFECYCLE] service=cp event=fork_cleanup_required childSessionId={} failureType={}",
                    childSessionId, failure.getClass().getSimpleName());
        }
        return cleaned;
    }
    SessionForkService.ForkResult failAndRecover(SessionForkService.RequestClaim claim, RuntimeException failure,
                                      String userId, String workspaceId) {
        boolean cleaned;
        try {
            cleaned = cleanupAfterFailure(claim.childSessionId(), failure);
        } catch (RuntimeException cleanupFailure) {
            SessionForkService.logger.error("[LIFECYCLE] service=cp event=fork_cleanup_reconcile_failed childSessionId={} "
                            + "exceptionType={}",
                    claim.childSessionId(), cleanupFailure.getClass().getSimpleName());
            cleaned = false;
        }
        SessionForkRequest request = forkRequests.findById(claim.childSessionId()).orElse(null);
        if (request != null && SessionForkRequest.COMPLETED.equals(request.getState())) {
            return replayChild(claim.childSessionId(), userId, workspaceId);
        }
        if (!cleaned) {
            throw cleanupPending();
        }
        if (failure instanceof CpApiException apiException) {
            throw apiException;
        }
        if (failure instanceof CannotAcquireLockException) {
            throw forkInProgress();
        }
        SessionForkService.logger.error("[LIFECYCLE] service=cp event=session_fork_failed sourceSessionId={} childSessionId={} "
                        + "exceptionType={}",
                claim.sourceSessionId(), claim.childSessionId(), failure.getClass().getSimpleName());
        throw new CpApiException(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR",
                "Fork failed; retry with the same Idempotency-Key");
    }
    SessionForkService.ForkResult replayChild(UUID childSessionId, String userId, String workspaceId) {
        Session child = sessionService.requireCurrent(childSessionId.toString(), userId, workspaceId);
        return new SessionForkService.ForkResult(child, true);
    }
    static String normalizeIdempotencyKey(String key) {
        if (key == null || key.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED",
                    "Idempotency-Key is required to fork a Session");
        }
        String normalized = key.trim();
        if (normalized.length() > 128) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "Idempotency-Key exceeds 128 characters");
        }
        return normalized;
    }
    static UUID parseUuid(String value, String field) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", field + " must be a UUID", e);
        }
    }
    static String requestHash(UUID sourceSessionId, UUID sourceBranchId, UUID anchorMessageId) {
        String canonical = sourceSessionId + "\u0000" + sourceBranchId + "\u0000" + anchorMessageId;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }
    static CpApiException idempotencyConflict() {
        return new CpApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_CONFLICT",
                "Idempotency-Key was already used with a different fork request");
    }
    static CpApiException idempotencyInProgress() {
        return new CpApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_REQUEST_IN_PROGRESS",
                "A fork request with this key is still in progress; retry with the same key");
    }
    static CpApiException forkInProgress() {
        return new CpApiException(HttpStatus.CONFLICT, "FORK_REQUEST_IN_PROGRESS",
                "The source Session is being changed; retry the fork request");
    }
    static CpApiException cleanupPending() {
        return new CpApiException(HttpStatus.SERVICE_UNAVAILABLE, "FORK_CLEANUP_PENDING",
                "Fork cleanup is pending; retry with the same Idempotency-Key");
    }
    static String safeDetail(RuntimeException failure) {
        if (failure instanceof CpApiException apiException) {
            return apiException.getMessage();
        }
        return "Fork failed; retry with the same Idempotency-Key";
    }
}
