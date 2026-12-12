package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.entity.SessionFollowUpItem;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionFollowUpItemRepository;
import com.cc01cc.p.xihe.cp.chat.service.BranchPathService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.files.FileBindingService;
import com.cc01cc.p.xihe.cp.files.FileStorageService;
import com.cc01cc.p.xihe.cp.files.dto.AttachmentInfo;
import com.cc01cc.p.xihe.cp.timeout.ToolTimeoutPolicy;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.TaskScheduler;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;

/** Extracted helpers. */
final class FollowUpQueueServiceSupport {
    private static final Logger logger = LoggerFactory.getLogger(FollowUpQueueService.class);
    private final FollowUpQueueService owner;
    private final SessionFollowUpItemRepository items;
    private final ChatRunRepository runs;
    private final FileStorageService files;
    private final FileBindingService fileBindings;
    private final BranchPathService branches;
    private final ObjectMapper mapper;
    private final ApplicationEventPublisher events;
    private final TaskScheduler taskScheduler;

    FollowUpQueueServiceSupport(FollowUpQueueService owner, SessionFollowUpItemRepository items,
                                ChatRunRepository runs, FileStorageService files,
                                FileBindingService fileBindings, BranchPathService branches,
                                ObjectMapper mapper, ApplicationEventPublisher events,
                                TaskScheduler taskScheduler) {
        this.owner = owner;
        this.items = items;
        this.runs = runs;
        this.files = files;
        this.fileBindings = fileBindings;
        this.branches = branches;
        this.mapper = mapper;
        this.events = events;
        this.taskScheduler = taskScheduler;
    }
    List<SessionFollowUpItem> outstanding(String sessionId) {
        return items.findBySessionIdAndStatusInOrderByQueueSequenceAsc(
                sessionId, SessionFollowUpItemRepository.OUTSTANDING_STATUSES);
    }
    FollowUpQueueSnapshot snapshotLocked(String sessionId) {
        List<SessionFollowUpItem> rows = items.findBySessionIdAndStatusInOrderByQueueSequenceAsc(
                sessionId, List.of(SessionFollowUpItem.STATUS_QUEUED, SessionFollowUpItem.STATUS_PAUSED,
                        SessionFollowUpItem.STATUS_ADMITTED, SessionFollowUpItem.STATUS_COMPLETED,
                        SessionFollowUpItem.STATUS_WITHDRAWN));
        List<FollowUpItemView> views = new ArrayList<>(rows.size());
        long count = 0;
        boolean paused = false;
        String pauseReason = null;
        for (SessionFollowUpItem row : rows) {
            boolean outstanding = SessionFollowUpItemRepository.OUTSTANDING_STATUSES.contains(row.getStatus());
            if (outstanding) {
                count++;
            }
            if (SessionFollowUpItem.STATUS_PAUSED.equals(row.getStatus())) {
                paused = true;
                if (pauseReason == null) {
                    pauseReason = row.getPauseReason();
                }
            }
            views.add(new FollowUpItemView(row.getId(), row.getQueueSequence(), row.getStatus(), row.getContent(),
                    attachmentInfos(row.getAttachmentRefs()), row.getBranchId(), row.getAnchorRunId(),
                    row.getPauseReason(), row.getChildRunId(), row.getChildMessageId(),
                    row.getCreatedAt(), row.getUpdatedAt(),
                    row.getSourceKind(),
                    row.getFromSessionId() == null
                            ? null : java.util.UUID.fromString(row.getFromSessionId()),
                    row.getExpectedRevision()));
        }
        String state = paused ? "paused" : count == 0 ? "empty" : "queued";
        return new FollowUpQueueSnapshot(sessionId, state, count, FollowUpQueueService.CAPACITY_LIMIT, pauseReason, List.copyOf(views));
    }
    List<FileStorageService.ChatAttachment> validateAttachmentOwnership(
            Session session, List<String> ids, boolean admission) {
        List<FileStorageService.ChatAttachment> result = new ArrayList<>();
        Set<UUID> seen = new java.util.HashSet<>();
        for (String id : ids == null ? List.<String>of() : ids) {
            UUID uuid = parseUuid(id, "attachmentId");
            if (!seen.add(uuid)) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Duplicate attachment id");
            }
            FileStorageService.ChatAttachment file = fileBindings.findChatAttachment(uuid)
                    .orElseThrow(() -> new CpApiException(HttpStatus.CONFLICT, "ATTACHMENT_NOT_FOUND",
                            "Follow-up attachment is no longer available"));
            if (!session.getId().equals(file.sessionId())
                    || !session.getWorkspaceId().equals(
                            file.content().file().workspaceId().toString())
                    || !session.getUserId().equals(
                            file.content().file().ownerUserId().toString())
                    || (admission && file.messageId() != null)) {
                throw new CpApiException(HttpStatus.CONFLICT, "ATTACHMENT_NOT_AVAILABLE",
                        "Follow-up attachment is no longer available to this Session");
            }
            result.add(file);
        }
        return result;
    }
    ArrayNode attachmentRefs(
            List<FileStorageService.ChatAttachment> attachments) {
        ArrayNode refs = mapper.createArrayNode();
        for (FileStorageService.ChatAttachment file : attachments) {
            refs.add(file.fileId().toString());
        }
        return refs;
    }
    List<AttachmentInfo> attachmentInfos(JsonNode refs) {
        List<String> ids = attachmentIds(refs);
        if (ids.isEmpty()) {
            return List.of();
        }
        Map<UUID, FileStorageService.FileContent> filesById = new LinkedHashMap<>();
        files.findContents(ids.stream().map(id -> UUID.fromString(id)).toList())
                .forEach(file -> filesById.put(file.file().id(), file));
        List<AttachmentInfo> result = new ArrayList<>(ids.size());
        for (String id : ids) {
            FileStorageService.FileContent file = filesById.get(UUID.fromString(id));
            if (file != null) {
                result.add(new AttachmentInfo(
                        file.file().id().toString(), file.file().filename(),
                        file.mimeType(), file.sizeBytes(),
                        "/api/v1/files/" + file.file().id()));
            }
        }
        return List.copyOf(result);
    }
    static List<String> attachmentIds(JsonNode refs) {
        List<String> result = new ArrayList<>();
        if (refs != null && refs.isArray()) {
            refs.forEach(ref -> result.add(canonicalUuid(ref.asText(), "attachmentId")));
        }
        return List.copyOf(result);
    }
    String canonicalBranchId(String sessionId, String requestedBranchId) {
        String value;
        try {
            value = UUID.fromString(requestedBranchId).toString();
        } catch (IllegalArgumentException invalid) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "branchId must be a UUID");
        }
        branches.resolveVisibility(sessionId, value);
        return value;
    }
    String requestHash(String sessionId, FollowUpCreateRequest request,
                               Map<String, Integer> timeouts, boolean unboundSession,
                               String toolMode) {
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("sessionId", sessionId);
        canonical.put("content", request.content());
        canonical.put("attachments", canonicalAttachmentIds(request.attachments()));
        canonical.put("branchId", canonicalUuid(request.branchId(), "branchId"));
        canonical.put("toolMode", toolMode == null || toolMode.isBlank() ? "none" : toolMode);
        if (!timeouts.isEmpty()) {
            canonical.put("toolTimeouts", new TreeMap<>(timeouts));
        }
        if (unboundSession) {
            canonical.put("provider", request.provider() == null ? "" : request.provider());
            canonical.put("model", request.model() == null ? "" : request.model());
        }
        try {
            byte[] bytes = mapper.writeValueAsBytes(canonical);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (JacksonException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("Unable to hash Follow-up request", e);
        }
    }
    static List<String> canonicalAttachmentIds(List<String> ids) {
        if (ids == null) {
            return List.of();
        }
        return ids.stream().map(id -> canonicalUuid(id, "attachmentId")).toList();
    }
    static String canonicalUuid(String value, String field) {
        try {
            return UUID.fromString(value).toString();
        } catch (RuntimeException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", field + " must be a UUID");
        }
    }
    static Map<String, Integer> validateRequest(FollowUpCreateRequest request, boolean unboundProvider) {
        if (request == null || request.content() == null || request.content().isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "content is required");
        }
        if (unboundProvider && (request.provider() == null) != (request.model() == null)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "provider and model must be provided together");
        }
        if (request.branchId() == null || request.branchId().isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "branchId is required");
        }
        if (request.attachments() != null && request.attachments().size() > 20) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Too many attachments");
        }
        Map<String, Integer> timeouts = new LinkedHashMap<>();
        if (request.toolTimeouts() != null) {
            for (Map.Entry<String, Integer> entry : request.toolTimeouts().entrySet()) {
                String tool = entry.getKey() == null ? "" : entry.getKey().trim();
                Integer seconds = entry.getValue();
                if (tool.isEmpty() || seconds == null || seconds < 1
                        || seconds > ToolTimeoutPolicy.MAX_BUDGET_SECONDS) {
                    throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                            "toolTimeouts values require a nonblank tool name and integer seconds from 1 to "
                                    + ToolTimeoutPolicy.MAX_BUDGET_SECONDS);
                }
                if (timeouts.putIfAbsent(tool, seconds) != null) {
                    throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                            "toolTimeouts contains duplicate tool names after trimming");
                }
            }
        }
        return Map.copyOf(timeouts);
    }
    static void validateIdempotencyKey(String key) {
        if (key == null || key.isBlank() || key.length() > 128) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "Idempotency-Key must contain 1 to 128 characters");
        }
    }
    static void withdrawRow(SessionFollowUpItem item) {
        item.setStatus(SessionFollowUpItem.STATUS_WITHDRAWN);
        item.setWithdrawnAt(Instant.now());
        item.setContent(null);
        item.setAttachmentRefs(null);
    }
    static UUID parseUuid(String value, String field) {
        try {
            return UUID.fromString(value);
        } catch (RuntimeException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", field + " must be a UUID");
        }
    }
    static CpApiException conflict(String code, String detail) {
        return new CpApiException(HttpStatus.CONFLICT, code, detail);
    }
    static CpApiException notFound(String code, String detail) {
        return new CpApiException(HttpStatus.NOT_FOUND, code, detail);
    }
    void publishEventOrDeferWake(Object event) {
        if (!(event instanceof FollowUpQueueWakeupEvent wake)) {
            events.publishEvent(event);
            return;
        }
        Instant now = Instant.now();
        Instant leaseExpiry = runs.findLatestLeaseExpiryAfter(wake.sessionId(), now);
        if (leaseExpiry == null) {
            events.publishEvent(event);
            return;
        }
        Instant retryAt = leaseExpiry.plusMillis(FollowUpQueueService.LEASE_RECHECK_MARGIN_MILLIS);
        try {
            var scheduled = taskScheduler.schedule(() -> publishEventOrDeferWake(wake), retryAt);
            if (scheduled == null) {
                throw new IllegalStateException("Task scheduler rejected Follow-up lease retry");
            }
            FollowUpQueueService.logger.info("[LIFECYCLE] service=cp event=follow_up_wakeup_deferred sessionId={} retryAt={}",
                    wake.sessionId(), retryAt);
        } catch (RuntimeException e) {
            FollowUpQueueService.logger.error("[LIFECYCLE] service=cp event=follow_up_wakeup_schedule_failed sessionId={} retryAt={}",
                    wake.sessionId(), retryAt, e);
            throw e;
        }
    }
}
