package com.cc01cc.p.xihe.cp.context.service;

import com.cc01cc.p.xihe.cp.context.entity.ContextEvent;
import com.cc01cc.p.xihe.cp.context.entity.ContextProjection;
import com.cc01cc.p.xihe.cp.context.repository.ContextProjectionRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.List;
import java.util.Optional;

@Service
public class ContextProjectionService {
    private static final Logger logger = LoggerFactory.getLogger(ContextProjectionService.class);
    private static final String AGENT_CONTEXT_TYPE = "agent_context";
    public static final int WINDOW_VERSION = 1;
    public static final int WINDOW_MAX_MESSAGES = 1000;
    public static final long WINDOW_MAX_BYTES = 1024L * 1024L;
    private final EventStoreService eventStoreService;
    private final ContextProjectionRepository projectionRepository;
    private final com.cc01cc.p.xihe.cp.chat.service.BranchPathService branchPathService;
    private final ObjectMapper objectMapper;
    private final ContextProjectionToolMasker toolMasker;
    private final ContextProjectionEpochSupport epochSupport;
    private final ContextProjectionPruneSupport pruneSupport;
    public ContextProjectionService(EventStoreService eventStoreService,
                                    ContextProjectionRepository projectionRepository,
                                    com.cc01cc.p.xihe.cp.chat.service.BranchPathService branchPathService,
                                    ObjectMapper objectMapper) {
        this.eventStoreService = eventStoreService;
        this.projectionRepository = projectionRepository;
        this.branchPathService = branchPathService;
        this.objectMapper = objectMapper;
        this.toolMasker = new ContextProjectionToolMasker(objectMapper);
        this.epochSupport = new ContextProjectionEpochSupport(objectMapper);
        this.pruneSupport = new ContextProjectionPruneSupport(objectMapper, this.toolMasker);
    }
    @Transactional
    public long deleteSessionProjection(String sessionId) {
        return projectionRepository.deleteBySessionId(sessionId);
    }
    @Transactional(readOnly = true)
    public ObjectNode projectUpTo(String sessionId, long upToSequence) {
        return projectUpTo(sessionId, upToSequence, branchPathService.rootVisibility(sessionId));
    }
    @Transactional(readOnly = true)
    public ObjectNode projectUpTo(String sessionId, long upToSequence,
                                  com.cc01cc.p.xihe.cp.chat.service.BranchPathService.BranchVisibility visibility) {
        ObjectNode context = emptyContext(sessionId);
        ContextProjectionToolMasker.ReplayState replay = new ContextProjectionToolMasker.ReplayState();
        List<ContextEvent> events = eventStoreService.read(sessionId, 0L, visibility);
        for (ContextEvent event : events) {
            if (event.getSequence() > upToSequence) {
                break;
            }
            context = apply(context, event, replay);
        }
        return context;
    }
    @Transactional(readOnly = true)
    public ObjectNode project(String sessionId, Long afterSequence) {
        return project(sessionId, afterSequence, branchPathService.rootVisibility(sessionId));
    }
    @Transactional(readOnly = true)
    public ObjectNode project(String sessionId, Long afterSequence,
                              com.cc01cc.p.xihe.cp.chat.service.BranchPathService.BranchVisibility visibility) {
        if (afterSequence != null && afterSequence > 0) {
            logger.debug("afterSequence={} is a cursor hint; replaying full visible history for session {}",
                    afterSequence, sessionId);
        }
        ObjectNode context = emptyContext(sessionId);
        ContextProjectionToolMasker.ReplayState replay = new ContextProjectionToolMasker.ReplayState();
        List<ContextEvent> events = eventStoreService.read(sessionId, 0L, visibility);
        for (ContextEvent event : events) {
            context = apply(context, event, replay);
        }
        return context;
    }
    @Transactional
    public ObjectNode projectAndSave(String sessionId, String workspaceId, String userId, long afterSequence) {
        return projectAndSave(sessionId, workspaceId, userId, afterSequence, null);
    }
    @Transactional(readOnly = true)
    public JsonNode currentHistoryMessages(String sessionId, String branchId) {
        if (sessionId == null || sessionId.isBlank() || branchId == null || branchId.isBlank()) {
            return objectMapper.createArrayNode();
        }
        return projectionRepository
                .findBySessionIdAndProjectionTypeAndBranchId(sessionId, AGENT_CONTEXT_TYPE, branchId)
                .map(projection -> projectionMessages(projection.getPayload()))
                .orElseGet(() -> objectMapper.createArrayNode());
    }
    private JsonNode projectionMessages(String payload) {
        try {
            JsonNode messages = objectMapper.readTree(payload).path("messages");
            return messages.isArray() ? messages : objectMapper.createArrayNode();
        } catch (tools.jackson.core.JacksonException exception) {
            throw new IllegalStateException("stored context projection is not JSON", exception);
        }
    }
    private static final java.util.Set<String> APPEND_ONLY_EVENT_TYPES = java.util.Set.of(
            "prompt.admitted", "llm.token", "assistant.responded", "tool.called", "tool.result",
            "context.source_changed", "context.env_updated", "epoch.started", "epoch.replaced",
            "runtime.state_cleared");
    public record IncrementalProjection(ObjectNode context, int suffixEvents) {
    }
    public Optional<IncrementalProjection> tryIncrementalProjection(
            String sessionId, String branchId,
            com.cc01cc.p.xihe.cp.chat.service.BranchPathService.BranchVisibility visibility) {
        Optional<ContextProjection> stored = projectionRepository
                .findBySessionIdAndProjectionTypeAndBranchId(sessionId, AGENT_CONTEXT_TYPE, branchId);
        if (stored.isEmpty()) {
            return Optional.empty();
        }
        ContextProjection projection = stored.get();
        long storedSequence = projection.getLatestSequence() == null ? 0L : projection.getLatestSequence();
        if (storedSequence <= 0) {
            return Optional.empty();
        }
        Long latestSequence = eventStoreService.getLatestSequence(sessionId);
        long latest = latestSequence == null ? 0L : latestSequence;
        if (storedSequence > latest) {
            logger.warn("[LIFECYCLE] service=cp event=context_projection_incremental_skip sessionId={}"
                    + " reason=projection_ahead storedSequence={} latestSequence={}",
                    sessionId, storedSequence, latest);
            return Optional.empty();
        }
        ObjectNode context;
        try {
            JsonNode parsed = objectMapper.readTree(projection.getPayload());
            if (!(parsed instanceof ObjectNode parsedObject)) {
                return Optional.empty();
            }
            context = parsedObject;
        } catch (tools.jackson.core.JacksonException invalidPayload) {
            logger.warn("[LIFECYCLE] service=cp event=context_projection_incremental_skip sessionId={}"
                    + " reason=invalid_payload", sessionId, invalidPayload);
            return Optional.empty();
        }
        JsonNode messages = context.get("messages");
        if (messages == null || !messages.isArray()) {
            return Optional.empty();
        }
        if (ContextProjectionWindow.containsNativeRecords(messages)) {
            return Optional.empty();
        }
        List<ContextEvent> suffix = eventStoreService.read(sessionId, storedSequence, visibility);
        if (suffix.isEmpty()) {
            return Optional.of(new IncrementalProjection(context, 0));
        }
        for (ContextEvent event : suffix) {
            String type = event.getEventType();
            boolean carrier = "assistant.responded".equals(type)
                    && parsePayload(event.getPayload()).path("message").has("nativeRecords");
            if (carrier || !APPEND_ONLY_EVENT_TYPES.contains(type)) {
                logger.debug("projection incremental skip session={} reason=suffix_rewrites_history type={}",
                        sessionId, type);
                return Optional.empty();
            }
        }
        ContextProjectionToolMasker.ReplayState replay = new ContextProjectionToolMasker.ReplayState();
        ObjectNode incremental = context;
        for (ContextEvent event : suffix) {
            incremental = apply(incremental, event, replay);
        }
        applyWindow(incremental);
        return Optional.of(new IncrementalProjection(incremental, suffix.size()));
    }
    @Transactional(readOnly = true)
    public Optional<String> currentSnapshotPayload(String sessionId, String branchId) {
        Optional<ContextProjection> stored = projectionRepository
                .findBySessionIdAndProjectionTypeAndBranchId(sessionId, AGENT_CONTEXT_TYPE, branchId);
        if (stored.isEmpty()) {
            return Optional.empty();
        }
        ContextProjection projection = stored.get();
        long storedSequence = projection.getLatestSequence() == null ? 0L : projection.getLatestSequence();
        if (storedSequence <= 0) {
            return Optional.empty();
        }
        Long latestSequence = eventStoreService.getLatestSequence(sessionId);
        long latest = latestSequence == null ? 0L : latestSequence;
        if (storedSequence != latest) {
            return Optional.empty();
        }
        if (!hasCurrentWindow(projection.getPayload())) {
            logger.debug("[LIFECYCLE] service=cp event=context_projection_window_migrate sessionId={} branchId={}",
                    sessionId, branchId);
            return Optional.empty();
        }
        return Optional.of(projection.getPayload());
    }
    public static ObjectNode applyWindow(ObjectNode context, ObjectMapper mapper,
                                         int maxMessages, long maxBytes) {
        return ContextProjectionWindow.applyWindow(context, mapper, maxMessages, maxBytes);
    }
    private void applyWindow(ObjectNode context) {
        applyWindow(context, objectMapper, WINDOW_MAX_MESSAGES, WINDOW_MAX_BYTES);
    }
    private static boolean hasCurrentWindow(ObjectNode context) {
        JsonNode window = context.get("window");
        return window != null && window.isObject() && window.path("version").asInt(-1) == WINDOW_VERSION;
    }
    private boolean hasCurrentWindow(String payload) {
        if (payload == null || payload.isBlank()) {
            return false;
        }
        try {
            JsonNode parsed = objectMapper.readTree(payload);
            return parsed instanceof ObjectNode object && hasCurrentWindow(object);
        } catch (tools.jackson.core.JacksonException invalidPayload) {
            return false;
        }
    }
    private static Long sequenceOf(JsonNode message) {
        return ContextProjectionWindow.sequenceOf(message);
    }
    @Transactional
    public ObjectNode projectAndSave(String sessionId, String workspaceId, String userId, long afterSequence,
                                     String branchId) {
        String effectiveBranch = (branchId == null || branchId.isBlank())
                ? branchPathService.ensureRootBranchId(sessionId)
                : branchId;
        branchPathService.lockSessionRow(sessionId);
        com.cc01cc.p.xihe.cp.chat.service.BranchPathService.BranchVisibility visibility =
                branchPathService.resolveVisibility(sessionId, effectiveBranch);
        Optional<IncrementalProjection> incremental =
                tryIncrementalProjection(sessionId, effectiveBranch, visibility);
        ObjectNode context;
        int suffixEvents = 0;
        if (incremental.isPresent()) {
            context = incremental.get().context();
            suffixEvents = incremental.get().suffixEvents();
            logger.debug("[LIFECYCLE] service=cp event=context_projection_incremental sessionId={} suffixEvents={}",
                    sessionId, suffixEvents);
        } else {
            context = project(sessionId, afterSequence, visibility);
        }
        long latestSequence = context.get("latest_sequence").asLong();
        context.put("branch_id", effectiveBranch);
        boolean alreadyWindowed = ContextProjectionWindow.hasCurrentWindow(context);
        applyWindow(context);
        if (incremental.isPresent() && suffixEvents == 0 && alreadyWindowed) {
            return context;
        }
        Optional<ContextProjection> existing =
                projectionRepository.findBySessionIdAndProjectionTypeAndBranchId(
                        sessionId, AGENT_CONTEXT_TYPE, effectiveBranch);
        ContextProjection projection = existing.orElseGet(() -> {
            ContextProjection created =
                    new ContextProjection(sessionId, workspaceId, userId, context.toString());
            created.setBranchId(effectiveBranch);
            return created;
        });
        projection.setWorkspaceId(workspaceId);
        projection.setUserId(userId);
        projection.setLatestSequence(latestSequence);
        projection.setPayload(context.toString());
        projectionRepository.save(projection);
        return context;
    }
    private ObjectNode apply(ObjectNode context, ContextEvent event, ContextProjectionToolMasker.ReplayState replay) {
        String type = event.getEventType();
        ObjectNode payload = parsePayload(event.getPayload());
        long sequence = event.getSequence();
        ArrayNode before = (ArrayNode) context.get("messages");
        int beforeSize = before.size();
        String runId = event.getCorrelationId();
        boolean carrier = type.equals("assistant.responded") && payload.path("message").has("nativeRecords");
        if (runId != null && List.of("tool.called", "tool.result", "llm.token").contains(type)
                && (replay.blockedRuns.contains(runId)
                || replay.runMessages.getOrDefault(runId, List.of()).stream().anyMatch(message -> message.has("nativeRecords")))) {
            context.put("latest_sequence", sequence);
            return context;
        }
        switch (type) {
            case "session.created" -> {
                epochSupport.setWorkspaceAndUser(context, payload);
                epochSupport.setEpoch(context, payload);
            }
            case "prompt.admitted" -> addMessage(context, payload, "human", sequence);
            case "llm.token" -> addMessage(context, payload, "ai", sequence);
            case "assistant.responded" -> {
                if (carrier) {
                    addNativeCarrier(context, payload, runId, sequence, replay);
                } else {
                    addMessage(context, payload, "ai", sequence);
                }
            }
            case "tool.called" -> toolMasker.addToolCalled(context, payload, runId, replay);
            case "tool.result" -> toolMasker.addToolResult(context, payload, sequence, runId, replay);
            case "context.source_changed" -> epochSupport.applySourceChanged(context, payload);
            case "context.env_updated" -> epochSupport.applyEnvUpdated(context, payload);
            case "epoch.started", "epoch.replaced" -> epochSupport.setEpoch(context, payload);
            case "runtime.state_cleared" -> epochSupport.clearRuntimeState(context);
            case "session.forked" -> recordFork(context, payload, replay);
            case "compaction.applied", "compaction.manual_applied" -> pruneSupport.applyCompaction(context, payload);
            case "context.prune" -> pruneSupport.applyPrune(context, payload, replay);
            default -> logger.debug("Unhandled event type in projection: {}", type);
        }
        if (!carrier && runId != null && !runId.isBlank()
                && List.of("llm.token", "assistant.responded", "tool.called", "tool.result").contains(type)) {
            ArrayNode current = (ArrayNode) context.get("messages");
            var tracked = replay.runMessages.computeIfAbsent(runId, ignored -> new java.util.ArrayList<>());
            for (int i = beforeSize; i < current.size(); i++) {
                tracked.add(current.get(i));
                replay.runOfMessage.put(current.get(i), runId);
            }
        }
        context.put("latest_sequence", sequence);
        return context;
    }
    private ObjectNode emptyContext(String sessionId) {
        ObjectNode context = objectMapper.createObjectNode();
        context.put("aggregate_id", sessionId);
        context.put("latest_sequence", 0L);
        context.set("messages", objectMapper.createArrayNode());
        epochSupport.emptyContextSlots(context);
        context.set("runtime_state", objectMapper.createObjectNode());
        context.set("metadata", objectMapper.createObjectNode());
        return context;
    }
    private void addMessage(ObjectNode context, ObjectNode payload, String role, long sequence) {
        String content = "";
        if (payload.has("message") && payload.get("message").isObject()) {
            ObjectNode msg = (ObjectNode) payload.get("message");
            content = msg.path("content").asText("");
        } else if (payload.has("content")) {
            content = payload.path("content").asText("");
        } else if (payload.has("result")) {
            content = payload.path("result").asText("");
        } else if (payload.has("rendered_text")) {
            content = payload.path("rendered_text").asText("");
        } else if (payload.has("token")) {
            content = payload.path("token").asText("");
        }
        ObjectNode message = objectMapper.createObjectNode();
        message.put("role", role);
        message.put("content", content);
        ContextProjectionPruneSupport.putSequence(message, sequence);
        String callId = payload.path("toolCallId").asText("");
        if (!callId.isBlank()) {
            message.put("tool_call_id", callId);
        }
        ArrayNode messages = (ArrayNode) context.get("messages");
        messages.add(message);
    }
    private void addNativeCarrier(ObjectNode context, ObjectNode payload, String runId, long sequence, ContextProjectionToolMasker.ReplayState replay) {
        if (runId == null || runId.isBlank()) {
            throw new IllegalArgumentException("Native carrier requires existing Run correlation");
        }
        ArrayNode messages = (ArrayNode) context.get("messages");
        var replaced = replay.runMessages.computeIfAbsent(runId, ignored -> new java.util.ArrayList<>());
        java.util.List<JsonNode> occurrences = new java.util.ArrayList<>();
        boolean removed = replay.blockedRuns.contains(runId);
        for (JsonNode previous : replaced) {
            occurrences.add(previous);
            occurrences.addAll(replay.carrierOccurrences.getOrDefault(previous, java.util.List.of()));
            boolean present = false;
            for (JsonNode current : messages) {
                present |= current == previous;
            }
            removed |= !present || previous.path("pruned").asBoolean(false);
        }
        for (int i = messages.size() - 1; i >= 0; i--) {
            JsonNode candidate = messages.get(i);
            if (replaced.stream().anyMatch(previous -> previous == candidate)) {
                messages.remove(i);
            }
        }
        replaced.clear();
        if (removed) {
            replay.blockedRuns.add(runId);
            return;
        }
        ObjectNode source = (ObjectNode) payload.get("message");
        ObjectNode message = objectMapper.createObjectNode();
        message.put("role", "ai");
        message.put("content", source.path("content").asText(""));
        ContextProjectionPruneSupport.putSequence(message, sequence);
        String apiTypeId = source.path("apiTypeId").asText("");
        JsonNode nativeRecords = source.get("nativeRecords");
        message.set("apiTypeId", source.get("apiTypeId").deepCopy());
        message.set("apiTypeVersion", source.get("apiTypeVersion").deepCopy());
        message.set("nativeRecords", toolMasker.maskNativeToolOutputs(apiTypeId, nativeRecords));
        messages.add(message);
        replaced.add(message);
        replay.carrierOccurrences.put(message, occurrences);
        replay.runOfMessage.put(message, runId);
    }
    private void recordFork(ObjectNode context, ObjectNode payload, ContextProjectionToolMasker.ReplayState replay) {
        ObjectNode metadata = (ObjectNode) context.get("metadata");
        ObjectNode forkInfo = objectMapper.createObjectNode();
        if (payload.has("source_session_id")) {
            forkInfo.put("source_session_id", payload.path("source_session_id").asText());
        }
        if (payload.has("anchor_message_id")) {
            forkInfo.put("anchor_message_id", payload.path("anchor_message_id").asText());
        }
        metadata.set("forked_from", forkInfo);
        JsonNode seed = payload.get("summary_seed");
        if (seed == null) {
            return;
        }
        if (!seed.isObject()
                || !seed.path("messages").isArray()
                || seed.path("contextEpoch").asText().isBlank()
                || payload.path("source_session_id").asText().isBlank()
                || payload.path("anchor_message_id").asText().isBlank()) {
            throw invalidForkSeed(context, "missing required child seed fields");
        }
        ArrayNode messages = objectMapper.createArrayNode();
        for (JsonNode sourceMessage : seed.path("messages")) {
            String role = sourceMessage.path("role").asText();
            if (!sourceMessage.isObject()
                    || !List.of("human", "ai", "tool").contains(role)
                    || !sourceMessage.path("content").isTextual()) {
                throw invalidForkSeed(context, "invalid projected message");
            }
            ObjectNode message = objectMapper.createObjectNode();
            for (String field : sourceMessage.propertyNames()) {
                message.set(field, sourceMessage.get(field));
            }
            if (role.equals("tool")) {
                message.put("content", sourceMessage.path("tool_name").asText("").equals("acquire_credential")
                        ? ContextProjectionToolMasker.CREDENTIAL_RESULT_PLACEHOLDER
                        : ContextProjectionToolMasker.UNSAFE_TOOL_RESULT_PLACEHOLDER);
                for (String sensitive : List.of("artifact_ref", "artifact_status", "size_bytes", "truncated", "error_code")) {
                    message.remove(sensitive);
                }
            }
            if (sourceMessage.has("nativeRecords")) {
                String apiTypeId = sourceMessage.path("apiTypeId").asText("");
                message.set("nativeRecords", toolMasker.maskNativeToolOutputs(apiTypeId, sourceMessage.get("nativeRecords")));
            }
            messages.add(message);
        }
        context.set("messages", messages);
        epochSupport.clearRuntimeState(context);
        ObjectNode epoch = (ObjectNode) context.get("epoch");
        if (epoch == null) {
            epochSupport.emptyContextSlots(context);
            epoch = (ObjectNode) context.get("epoch");
        }
        epoch.put("epoch_id", seed.path("contextEpoch").asText());
        String summary = seed.path("summary").asText("");
        String summaryHash = seed.path("summaryHash").asText("");
        if (summary.isBlank() != summaryHash.isBlank()) {
            throw invalidForkSeed(context, "summary and summaryHash must be present together");
        }
        if (!summary.isBlank()) {
            epoch.put("summary_hash", summaryHash);
            ArrayNode systemMessages = objectMapper.createArrayNode();
            systemMessages.add("Conversation summary of compacted history:");
            systemMessages.add(summary);
            epoch.set("system_messages", systemMessages);
        } else {
            epoch.put("summary_hash", "");
        }
    }
    private IllegalArgumentException invalidForkSeed(ObjectNode context, String detail) {
        logger.error("Invalid session.forked summary seed: sessionId={} reason={}",
                context.path("aggregate_id").asText(), detail);
        return new IllegalArgumentException("Invalid session.forked summary seed: " + detail);
    }
    private ObjectNode parsePayload(String payload) {
        try {
            if (payload == null || payload.isBlank()) {
                return objectMapper.createObjectNode();
            }
            return (ObjectNode) objectMapper.readTree(payload);
        } catch (Exception e) {
            logger.error("Failed to parse event payload as JSON", e);
            return objectMapper.createObjectNode();
        }
    }
}
