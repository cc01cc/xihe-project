package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Message;
import com.cc01cc.p.xihe.cp.operation.JobStateService;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.MessageRepository;
import com.cc01cc.p.xihe.cp.mcp.McpInvocationService;
import com.cc01cc.p.xihe.cp.chat.service.BranchPathService;
import com.cc01cc.p.xihe.cp.tool.ToolResultEntityRefs;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

@Service
public class MessageReadService {
    private static final Logger logger = LoggerFactory.getLogger(MessageReadService.class);
    public static final int MAX_FULL_READ_MESSAGES = SessionExportService.MAX_MESSAGES;
    private final MessageRepository messageRepository;
    private final ChatRunRepository chatRunRepository;
    private final McpInvocationService mcpInvocationService;
    private final JobStateService jobStateService;
    private final BranchPathService branchPathService;
    private final ObjectMapper objectMapper;
    private final SessionReadMemoryGuard memoryGuard;
    public MessageReadService(MessageRepository messageRepository,
                              ChatRunRepository chatRunRepository,
                              McpInvocationService mcpInvocationService,
                              JobStateService jobStateService,
                              BranchPathService branchPathService,
                              ObjectMapper objectMapper,
                              SessionReadMemoryGuard memoryGuard) {
        this.messageRepository = messageRepository;
        this.chatRunRepository = chatRunRepository;
        this.mcpInvocationService = mcpInvocationService;
        this.jobStateService = jobStateService;
        this.branchPathService = branchPathService;
        this.objectMapper = objectMapper;
        this.memoryGuard = memoryGuard;
    }
    public List<Map<String, Object>> listVisibleMessages(String sessionId, String workspaceId,
                                                          String rootBranchId,
                                                          BranchPathService.BranchVisibility visibility) {
        return listVisibleMessages(sessionId, workspaceId, rootBranchId, visibility, "messages.list");
    }
    public List<Map<String, Object>> listVisibleMessages(String sessionId, String workspaceId,
                                                          String rootBranchId,
                                                          BranchPathService.BranchVisibility visibility,
                                                          String endpointLabel) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Message message : messageRepository.findBySessionIdOrderByCreatedAtAsc(sessionId)) {
            if (!Message.VISIBILITY_USER.equals(message.getVisibility())) {
                continue;
            }
            if (isVisibleOnPath(message, sessionId, workspaceId, rootBranchId, visibility)) {
                result.add(toMessageDto(message));
            }
        }
        memoryGuard.observe(endpointLabel, result.size(), estimateResponseBytes(result));
        return result;
    }
    public Stream<Message> streamSessionMessages(String sessionId) {
        return messageRepository.streamBySessionIdOrderByCreatedAtAsc(sessionId);
    }
    public Iterator<Map<String, Object>> visibleMessageIterator(Iterator<Message> messages,
                                                                 String sessionId, String workspaceId,
                                                                 String rootBranchId,
                                                                 BranchPathService.BranchVisibility visibility,
                                                                 String endpointLabel) {
        return new Iterator<>() {
            private Map<String, Object> next;
            private boolean exhausted;
            private int visibleCount;
            private long estimatedBytes;
            private void advance() {
                if (exhausted) {
                    return;
                }
                while (messages.hasNext()) {
                    Message message = messages.next();
                    if (!Message.VISIBILITY_USER.equals(message.getVisibility())) {
                        continue;
                    }
                    if (!isVisibleOnPath(message, sessionId, workspaceId, rootBranchId, visibility)) {
                        continue;
                    }
                    Map<String, Object> dto = toMessageDto(message);
                    visibleCount += 1;
                    estimatedBytes += 256L + (dto.get("content") instanceof String content
                            ? 2L * content.length() : 0L);
                    next = dto;
                    return;
                }
                exhausted = true;
                memoryGuard.observe(endpointLabel, visibleCount, estimatedBytes);
            }
            @Override
            public boolean hasNext() {
                if (next == null) {
                    advance();
                }
                return next != null;
            }
            @Override
            public Map<String, Object> next() {
                if (next == null) {
                    advance();
                }
                if (next == null) {
                    throw new NoSuchElementException();
                }
                Map<String, Object> value = next;
                next = null;
                return value;
            }
        };
    }
    static long estimateResponseBytes(List<Map<String, Object>> messages) {
        long estimated = 0L;
        for (Map<String, Object> message : messages) {
            estimated += 256L;
            if (message.get("content") instanceof String content) {
                estimated += 2L * content.length();
            }
        }
        return estimated;
    }
    public static final int MAX_PAGE_LIMIT = 200;
    public record MessagePage(List<Map<String, Object>> messages, int limit, boolean truncated,
                              String nextCursor) {
    }
    private record MessageCursor(java.time.Instant createdAt, UUID id) {
    }
    public MessagePage listVisibleMessagesPage(String sessionId, String workspaceId,
                                               String rootBranchId,
                                               BranchPathService.BranchVisibility visibility,
                                               int limit, String beforeCursor) {
        int effectiveLimit = Math.max(1, Math.min(limit, MAX_PAGE_LIMIT));
        MessageCursor cursor = beforeCursor == null || beforeCursor.isBlank()
                ? null : decodeCursor(beforeCursor);
        List<Message> collected = new ArrayList<>();
        int batch = Math.max(effectiveLimit + 1, 64);
        while (true) {
            List<Message> page = cursor == null
                    ? messageRepository.findLatestPage(sessionId,
                            org.springframework.data.domain.PageRequest.of(0, batch))
                    : messageRepository.findPageBefore(sessionId, cursor.createdAt(), cursor.id(),
                            org.springframework.data.domain.PageRequest.of(0, batch));
            if (page.isEmpty()) {
                break;
            }
            for (Message message : page) {
                if (Message.VISIBILITY_USER.equals(message.getVisibility())
                        && isVisibleOnPath(message, sessionId, workspaceId, rootBranchId, visibility)) {
                    collected.add(message);
                }
                if (collected.size() > effectiveLimit) {
                    break;
                }
            }
            if (collected.size() > effectiveLimit || page.size() < batch) {
                break;
            }
            Message oldest = page.get(page.size() - 1);
            cursor = new MessageCursor(oldest.getCreatedAt(), oldest.getId());
        }
        boolean truncated = collected.size() > effectiveLimit;
        List<Message> window = new ArrayList<>(
                collected.subList(0, Math.min(effectiveLimit, collected.size())));
        java.util.Collections.reverse(window);
        List<Map<String, Object>> messages = new ArrayList<>(window.size());
        for (Message message : window) {
            messages.add(toMessageDto(message));
        }
        String nextCursor = truncated && !window.isEmpty()
                ? encodeCursor(window.get(0).getCreatedAt(), window.get(0).getId())
                : null;
        return new MessagePage(messages, effectiveLimit, truncated, nextCursor);
    }
    static String encodeCursor(java.time.Instant createdAt, UUID id) {
        String raw = createdAt.toString() + "|" + id;
        return java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
    private static MessageCursor decodeCursor(String cursor) {
        try {
            String raw = new String(java.util.Base64.getUrlDecoder().decode(cursor),
                    java.nio.charset.StandardCharsets.UTF_8);
            int split = raw.lastIndexOf('|');
            return new MessageCursor(java.time.Instant.parse(raw.substring(0, split)),
                    UUID.fromString(raw.substring(split + 1)));
        } catch (RuntimeException invalid) {
            throw new CpApiException(org.springframework.http.HttpStatus.BAD_REQUEST,
                    "INVALID_CURSOR", "before must be an opaque cursor returned by this endpoint");
        }
    }
    Optional<DispatchMessage> findDispatchMessage(String messageId) {        return messageRepository.findById(UUID.fromString(messageId))
                .map(message -> new DispatchMessage(
                        message.getSessionId(), message.getRunId(), message.getContent(), message.getAttachments()));
    }
    public long countSessionMessages(String sessionId) {
        return messageRepository.countBySessionId(sessionId);
    }
    private boolean isVisibleOnPath(Message message, String sessionId, String workspaceId,
                                    String rootBranchId,
                                    BranchPathService.BranchVisibility visibility) {
        String messageBranchId = message.getBranchId();
        if (messageBranchId == null || messageBranchId.isBlank()) {
            return false;
        }
        if (messageBranchId.equals(visibility.currentBranchId())) {
            return true;
        }
        if (!visibility.ancestorCutoffs().containsKey(messageBranchId)) {
            return false;
        }
        if (message.getRunId() == null || message.getRunId().isBlank()) {
            return messageBranchId.equals(rootBranchId);
        }
        try {
            BranchPathService.AnchorResolution cursor = branchPathService.resolveAnchor(
                    sessionId, workspaceId, message.getId().toString());
            return visibility.isVisible(cursor.branchId(), cursor.cursor());
        } catch (CpApiException e) {
            if ("BRANCH_ANCHOR_UNAVAILABLE".equals(e.getCode())
                    || "BRANCH_ANCHOR_RUN_ACTIVE".equals(e.getCode())
                    || "BRANCH_ANCHOR_ROLE_UNSUPPORTED".equals(e.getCode())) {
                return false;
            }
            throw e;
        }
    }
    private Map<String, Object> toMessageDto(Message message) {
        Map<String, Object> dto = new LinkedHashMap<>();
        dto.put("id", message.getId());
        dto.put("sessionId", message.getSessionId());
        dto.put("role", message.getRole().name());
        dto.put("content", message.getContent());
        dto.put("createdAt", message.getCreatedAt());
        if (message.getParticipantId() != null) {
            dto.put("participantId", message.getParticipantId());
        }
        putToolCalls(dto, message);
        putDelivery(dto, message);
        putReasoning(dto, message);
        if (message.getRunId() != null) {
            ChatRun run = chatRunRepository.findById(java.util.UUID.fromString(message.getRunId())).orElse(null);
            if (run != null && message.getSessionId().equals(run.getSessionId())) {
                dto.put("runId", run.getId());
                dto.put("runStatus", run.getStatus());
                dto.put("terminalOutcome", run.getTerminalOutcome());
                dto.put("errorCode", run.getErrorCode());
                dto.put("errorDetail", run.getErrorDetail());
                dto.put("partial", "partial".equals(run.getStatus()));
                dto.put("jobSummary", jobSummariesForRun(message.getRunId()));
            }
        }
        if (message.getAttachments() != null && !message.getAttachments().isBlank()) {
            try {
                List<Map<String, Object>> attachments = objectMapper.readValue(
                        message.getAttachments(), new TypeReference<List<Map<String, Object>>>() { });
                dto.put("attachments", attachments);
            } catch (Exception e) {
                logger.warn("Failed to parse attachments for message={}", message.getId(), e);
                dto.put("attachments", new ArrayList<>());
            }
        } else {
            dto.put("attachments", new ArrayList<>());
        }
        return dto;
    }
    private void putDelivery(Map<String, Object> dto, Message message) {
        String deliveryJson = message.getDelivery();
        if (deliveryJson == null || deliveryJson.isBlank()) {
            return;
        }
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> delivery = objectMapper.readValue(deliveryJson, Map.class);
            dto.put("delivery", delivery);
        } catch (tools.jackson.core.JacksonException | IllegalArgumentException e) {
            logger.warn("[LIFECYCLE] service=cp event=message_delivery_projection_failed messageId={} "
                            + "errorType={}", message.getId(), e.getClass().getSimpleName());
        }
    }
    private void putReasoning(Map<String, Object> dto, Message message) {
        String reasoning = message.getReasoning();
        if (reasoning == null || reasoning.isBlank()) {
            return;
        }
        dto.put("reasoning", reasoning);
    }
    private void putToolCalls(Map<String, Object> dto, Message message) {
        String snapshotJson = message.getToolCalls();
        if (snapshotJson == null || snapshotJson.isBlank()) {
            return;
        }
        try {
            var snapshot = objectMapper.readTree(snapshotJson);
            var calls = snapshot.path("calls");
            if (!calls.isArray() || calls.isEmpty()) {
                return;
            }
            List<Map<String, Object>> projected = objectMapper.convertValue(
                    calls, new TypeReference<List<Map<String, Object>>>() { });
            for (Map<String, Object> call : projected) {
                putSafeEntityRefs(call);
                Object result = call.get("result");
                if (!(result instanceof String text) || text.isBlank()) {
                    continue;
                }
                if (text.startsWith("{\"__xihe_truncated__\"")) {
                    Map<String, Object> legacy = readTruncationMarker(text);
                    if (legacy != null) {
                        call.put("result", legacy.get("result"));
                        call.put("resultTruncated", true);
                        call.put("resultBytes", legacy.get("chars"));
                        continue;
                    }
                }
                if (text.contains("[truncated: first ")
                        || text.contains("[output truncated: first ")) {
                    call.put("resultTruncated", true);
                }
            }
            dto.put("toolCalls", projected);
            if (snapshot.path("truncated").asBoolean(false)) {
                dto.put("toolCallsTruncated", true);
                dto.put("toolCallsTotal", snapshot.path("total").asInt(calls.size()));
            }
        } catch (tools.jackson.core.JacksonException | IllegalArgumentException e) {
            logger.warn("[LIFECYCLE] service=cp event=tool_calls_projection_failed messageId={} errorType={}",
                    message.getId(), e.getClass().getSimpleName(), e);
        }
    }
    private static void putSafeEntityRefs(Map<String, Object> call) {
        Object raw = call.remove(ToolResultEntityRefs.KEY);
        if (raw == null) {
            return;
        }
        try {
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> values = (List<Map<String, Object>>) raw;
            List<Map<String, Object>> safe = ToolResultEntityRefs.toWire(
                    ToolResultEntityRefs.normalizeExplicit(values, null));
            if (!safe.isEmpty()) {
                call.put(ToolResultEntityRefs.KEY, safe);
            }
        } catch (ClassCastException ignored) {
        }
    }
    private Map<String, Object> readTruncationMarker(String text) {
        try {
            var node = objectMapper.readTree(text);
            if (!node.path("__xihe_truncated__").asBoolean(false)) {
                return null;
            }
            int chars = node.path("__chars__").asInt(0);
            String prefix = node.path("__prefix__").asText("");
            String normalized = prefix + "\n[truncated: first " + prefix.length()
                    + " of " + chars + " chars]";
            Map<String, Object> parsed = new LinkedHashMap<>();
            parsed.put("result", normalized);
            parsed.put("chars", chars);
            return parsed;
        } catch (RuntimeException e) {
            return null;
        }
    }
    private List<Map<String, Object>> jobSummariesForRun(String runId) {
        List<Map<String, Object>> summaries = new ArrayList<>();
        try {
            Map<String, String> toolNamesByCall = mcpInvocationService.toolNamesByCallForRun(runId);
            for (com.cc01cc.p.xihe.cp.operation.entity.WorkspaceJob row : jobStateService.listByRun(runId)) {
                Map<String, Object> summary = new LinkedHashMap<>();
                summary.put("jobId", row.getId().toString());
                summary.put("workspaceId", row.getWorkspaceId().toString());
                String toolCallId = row.getToolCallId() == null ? null : row.getToolCallId().toString();
                summary.put("toolCallId", toolCallId);
                String toolName = toolCallId == null ? null
                        : toolNamesByCall.get(toolCallId.toLowerCase(java.util.Locale.ROOT));
                summary.put("toolName", toolName);
                summary.put("status", row.getStatus());
                summary.put("scope", row.getScope());
                summary.put("startedAt", row.getStartedAt() == null ? null : row.getStartedAt().toString());
                summary.put("endedAt", row.getEndedAt() == null ? null : row.getEndedAt().toString());
                summaries.add(summary);
            }
        } catch (RuntimeException e) {
            logger.warn("[LIFECYCLE] service=cp event=job_summary_projection_failed runId={} error={}",
                    runId, e.getMessage());
        }
        logger.info("[LIFECYCLE] service=cp event=job_summary_loaded runId={} count={}", runId, summaries.size());
        return summaries;
    }
    record DispatchMessage(String sessionId, String runId, String content, String attachments) {
    }
}
