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

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Service
public class ContextProjectionService {

    private static final Logger logger = LoggerFactory.getLogger(ContextProjectionService.class);

    /** Durable projection type of {@link ContextProjection}'s default. */
    private static final String AGENT_CONTEXT_TYPE = "agent_context";

    /**
     * BL-302 ② (D-163, 2026-11-05): the durable payload carries a *window* view of the conversation
     * tail. Nothing in the database is deleted — older content stays in the event log (and in the
     * rows that predate this change); the window only decides what is materialized into the stored
     * and served payload, and the read path rebuilds earlier content from the event log on demand.
     *
     * <p>Budget: serialized UTF-8 bytes of the {@code messages} array is the primary budget
     * ({@link #WINDOW_MAX_BYTES}); the message count is a hard cap ({@link #WINDOW_MAX_MESSAGES})
     * except for a single turn larger than the budget (a turn is never split, so its tool pairs
     * never break).</p>
     */
    public static final int WINDOW_VERSION = 1;
    public static final int WINDOW_MAX_MESSAGES = 1000;
    public static final long WINDOW_MAX_BYTES = 1024L * 1024L;

    private final EventStoreService eventStoreService;
    private final ContextProjectionRepository projectionRepository;
    private final com.cc01cc.p.xihe.cp.service.BranchPathService branchPathService;
    private final ObjectMapper objectMapper;

    public ContextProjectionService(EventStoreService eventStoreService,
                                    ContextProjectionRepository projectionRepository,
                                    com.cc01cc.p.xihe.cp.service.BranchPathService branchPathService,
                                    ObjectMapper objectMapper) {
        this.eventStoreService = eventStoreService;
        this.projectionRepository = projectionRepository;
        this.branchPathService = branchPathService;
        this.objectMapper = objectMapper;
    }

    /**
     * PLAN-0470 (decision #15): session-scoped projection cleanup owned by
     * Context; runs inside the caller's Session deletion transaction.
     */
    @Transactional
    public long deleteSessionProjection(String sessionId) {
        return projectionRepository.deleteBySessionId(sessionId);
    }

    /**
     * PLAN-0410 T2.1: Session-root scoped read (the pre-branch default; a
     * Session without a root row can only hold Session/global events).
     */
    @Transactional(readOnly = true)
    public ObjectNode projectUpTo(String sessionId, long upToSequence) {
        return projectUpTo(sessionId, upToSequence, branchPathService.rootVisibility(sessionId));
    }

    /**
     * PLAN-0410 T2.1: branch-path filtered projection up to
     * {@code upToSequence} (global + ancestor prefix + current branch events).
     */
    @Transactional(readOnly = true)
    public ObjectNode projectUpTo(String sessionId, long upToSequence,
                                  com.cc01cc.p.xihe.cp.service.BranchPathService.BranchVisibility visibility) {
        ObjectNode context = emptyContext(sessionId);
        ReplayState replay = new ReplayState();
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

    /**
     * PLAN-0410 T2.1 / PLAN-0416 T2.4: branch-path filtered projection of the
     * visible events.
     *
     * <p>The projection always replays the full visible history. {@code
     * afterSequence} is a caller cursor/cache hint only and never a read
     * filter: a suffix rebuild cannot resolve the facts later events depend on
     * (a native carrier replaces its Run's earlier events, a prune tombstone
     * names an earlier sequence, a compaction truncates earlier messages), so a
     * truncated read yields an empty or orphaned-suffix projection that no
     * longer equals the state a live run sees.</p>
     */
    @Transactional(readOnly = true)
    public ObjectNode project(String sessionId, Long afterSequence,
                              com.cc01cc.p.xihe.cp.service.BranchPathService.BranchVisibility visibility) {
        if (afterSequence != null && afterSequence > 0) {
            logger.debug("afterSequence={} is a cursor hint; replaying full visible history for session {}",
                    afterSequence, sessionId);
        }
        ObjectNode context = emptyContext(sessionId);
        ReplayState replay = new ReplayState();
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

    /**
     * PLAN-0666 M1b: read the stored projection's {@code messages} array without replaying events.
     *
     * <p>The dispatch path needs the pre-turn history for the context fingerprint (one jsonb read by
     * the {@code (session_id, projection_type, branch_id)} key); replaying the whole event stream
     * there would be an unacceptable cost on the hot path. A missing projection means "no history
     * yet" and is reported as an empty array, not as an error.
     */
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

    /**
     * BL-305: event types whose projection effect is strictly "append a message" or "replace a
     * whole top-level slot" — safe to apply on top of a stored projection. Everything else
     * (carrier-mode {@code assistant.responded}, compaction, prune, fork, unknown types) can
     * rewrite earlier facts and therefore forces the full replay.
     */
    private static final java.util.Set<String> APPEND_ONLY_EVENT_TYPES = java.util.Set.of(
            "prompt.admitted", "llm.token", "assistant.responded", "tool.called", "tool.result",
            "context.source_changed", "context.env_updated", "epoch.started", "epoch.replaced",
            "runtime.state_cleared");

    /** BL-305: the stored projection plus the number of suffix events replayed onto it. */
    public record IncrementalProjection(ObjectNode context, int suffixEvents) {
    }

    /**
     * BL-305 (P1): build the snapshot from the stored projection plus the event suffix instead of
     * replaying the whole visible history. {@link Optional#empty()} means "the stored projection
     * cannot be trusted for an incremental append" (missing, carrier-bearing, unparsable, ahead of
     * the event log, or the suffix can rewrite earlier facts) — the caller then does the full
     * replay, so correctness never depends on this fast path.
     *
     * <p>Why it is safe: {@link #apply} is deterministic and, for the append-only whitelist, reads
     * only the current context. Carrier bookkeeping lives in {@link ReplayState} and can name
     * earlier events, so a carrier anywhere (stored payload or suffix) forces the full replay.</p>
     */
    public Optional<IncrementalProjection> tryIncrementalProjection(
            String sessionId, String branchId,
            com.cc01cc.p.xihe.cp.service.BranchPathService.BranchVisibility visibility) {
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
        if (containsNativeRecords(messages)) {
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
        ReplayState replay = new ReplayState();
        ObjectNode incremental = context;
        for (ContextEvent event : suffix) {
            incremental = apply(incremental, event, replay);
        }
        // BL-302 ②: the returned context is the same windowed view projectAndSave persists/serves, so
        // incremental catch-up stays byte-identical to a windowed full replay (idempotent re-window).
        applyWindow(incremental);
        return Optional.of(new IncrementalProjection(incremental, suffix.size()));
    }

    /**
     * BL-305 (P1): the stored payload when the projection is exactly at the event-log head.
     *
     * <p>This is the read path for a dispatch that has nothing new to fold in: the caller can write
     * the stored JSON straight to the response instead of reparsing and re-serializing it. Any other
     * state (missing, behind, ahead) returns empty so the caller falls back to
     * {@link #projectAndSave}.</p>
     */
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
        // BL-302 ②: a payload without the current window metadata predates the windowing change
        // (or was written by an older build). Returning it verbatim would keep serving the old
        // multi-megabyte body, so the caller falls back to projectAndSave, which re-windows the
        // stored context in place (no DB row is deleted or recreated).
        if (!hasCurrentWindow(projection.getPayload())) {
            logger.debug("[LIFECYCLE] service=cp event=context_projection_window_migrate sessionId={} branchId={}",
                    sessionId, branchId);
            return Optional.empty();
        }
        return Optional.of(projection.getPayload());
    }

    /**
     * BL-302 ②: apply the conversation window to {@code context} in place.
     *
     * <p>The window is the largest suffix of whole turns whose serialized messages fit
     * {@code maxBytes} and {@code maxMessages}; turns are delimited by {@code human} messages so an
     * assistant tool-call declaration and its tool results always stay in the same window. Nothing
     * is mutated inside a kept message — the kept rows are byte-identical to the full replay's
     * corresponding suffix. {@code droppedMessages} accumulates across incremental rebuilds
     * (dropped content is still in the DB, it is simply not materialized any more).</p>
     */
    public static ObjectNode applyWindow(ObjectNode context, ObjectMapper mapper,
                                         int maxMessages, long maxBytes) {
        JsonNode node = context.get("messages");
        if (!(node instanceof ArrayNode messages)) {
            return context;
        }
        int size = messages.size();
        JsonNode previousWindow = context.get("window");
        long previousDropped = previousWindow == null ? 0L : previousWindow.path("droppedMessages").asLong(0L);
        JsonNode previousRange = previousWindow == null ? null : previousWindow.get("droppedRange");
        Long previousFrom = sequenceOrNull(previousRange, "fromSequence");
        Long previousTo = sequenceOrNull(previousRange, "toSequence");

        long[] suffixBytes = new long[size + 1];
        for (int i = size - 1; i >= 0; i--) {
            suffixBytes[i] = utf8Length(messages.get(i).toString())
                    + (i + 1 < size ? 1L : 0L) + suffixBytes[i + 1];
        }
        java.util.List<Integer> boundaries = new java.util.ArrayList<>();
        boundaries.add(0);
        for (int i = 1; i < size; i++) {
            if ("human".equals(messages.get(i).path("role").asText(""))) {
                boundaries.add(i);
            }
        }
        // Largest suffix of whole turns within budget; the last turn is kept even when alone it
        // exceeds the budget (a turn / tool pair is never split).
        int start = boundaries.get(boundaries.size() - 1);
        for (int boundary : boundaries) {
            int kept = size - boundary;
            long bytes = 2L + suffixBytes[boundary];
            if (kept <= maxMessages && bytes <= maxBytes) {
                start = boundary;
                break;
            }
        }
        Long droppedFirst = start > 0 ? sequenceOf(messages.get(0)) : null;
        Long droppedLast = start > 0 ? sequenceOf(messages.get(start - 1)) : null;
        if (start > 0) {
            ArrayNode kept = mapper.createArrayNode();
            for (int i = start; i < size; i++) {
                kept.add(messages.get(i));
            }
            context.set("messages", kept);
        }
        ArrayNode keptMessages = (ArrayNode) context.get("messages");
        ObjectNode window = mapper.createObjectNode();
        window.put("version", WINDOW_VERSION);
        window.put("keptMessages", keptMessages.size());
        window.put("keptBytes", utf8Length(keptMessages.toString()));
        window.put("droppedMessages", previousDropped + start);
        ObjectNode droppedRange = mapper.createObjectNode();
        Long rangeFrom = previousFrom != null ? previousFrom : droppedFirst;
        Long rangeTo = previousTo;
        if (droppedLast != null) {
            rangeTo = rangeTo == null ? droppedLast : Math.max(rangeTo, droppedLast);
        }
        if (rangeFrom != null) {
            droppedRange.put("fromSequence", rangeFrom);
        }
        if (rangeTo != null) {
            droppedRange.put("toSequence", rangeTo);
        }
        window.set("droppedRange", droppedRange);
        if (keptMessages.size() > 0) {
            Long firstKept = sequenceOf(keptMessages.get(0));
            if (firstKept != null) {
                window.put("firstKeptSequence", firstKept);
            }
        }
        window.put("windowHash", sha256Hex(keptMessages.toString()));
        context.set("window", window);
        return context;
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

    private static Long sequenceOrNull(JsonNode node, String field) {
        if (node == null || !node.isObject()) {
            return null;
        }
        JsonNode value = node.get(field);
        return value != null && value.isNumber() ? value.asLong() : null;
    }

    private static Long sequenceOf(JsonNode message) {
        if (message == null || !message.isObject()) {
            return null;
        }
        JsonNode sequence = message.get("sequence");
        return sequence != null && sequence.isNumber() ? sequence.asLong() : null;
    }

    private static long utf8Length(String value) {
        return value.getBytes(StandardCharsets.UTF_8).length;
    }

    private static boolean containsNativeRecords(JsonNode messages) {
        for (JsonNode message : messages) {
            if (message.has("nativeRecords")) {
                return true;
            }
        }
        return false;
    }

    /**
     * PLAN-0410 T2.1/T2.3: projection upsert keyed by
     * (session_id, projection_type, branch_id) — the cache key carries the
     * branchId. A null branchId bootstraps the Session root (legacy callers);
     * a supplied branchId must resolve inside this Session (fail-closed).
     * The projected payload carries {@code branch_id} so Agent-side consumers
     * know which branch CP resolved for them.
     */
    @Transactional
    public ObjectNode projectAndSave(String sessionId, String workspaceId, String userId, long afterSequence,
                                     String branchId) {
        String effectiveBranch = (branchId == null || branchId.isBlank())
                ? branchPathService.ensureRootBranchId(sessionId)
                : branchId;
        // PLAN-0410 T3.1: serialize the three-key upsert on the Session row
        // BEFORE reading the event set — concurrent first writes otherwise
        // both INSERT and the loser dies on uq_context_projections_*
        // (HTTP 500); serializing also keeps the stored payload monotonic.
        branchPathService.lockSessionRow(sessionId);
        com.cc01cc.p.xihe.cp.service.BranchPathService.BranchVisibility visibility =
                branchPathService.resolveVisibility(sessionId, effectiveBranch);
        // BL-305: reuse the stored projection and replay only the suffix when that is provably
        // equivalent to a full replay; otherwise fall back to the historical full rebuild.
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
        // BL-302 ②: materialize only the conversation tail; latest_sequence stays the event-log head
        // and window.firstKeptSequence records where the materialized window starts.
        boolean alreadyWindowed = hasCurrentWindow(context);
        applyWindow(context);

        if (incremental.isPresent() && suffixEvents == 0 && alreadyWindowed) {
            // Nothing was appended and the stored row already carries the current window: the hot
            // read path must not re-serialize a multi-megabyte payload just to rewrite it.
            return context;
        }

        // PLAN-0410 field-matrix §2 #6: explicit three-key lookup + insert.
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

    private static final class ReplayState {
        final java.util.Map<String, java.util.List<JsonNode>> runMessages = new java.util.HashMap<>();
        final java.util.Map<JsonNode, java.util.Set<String>> carrierHashes = new java.util.IdentityHashMap<>();
        final java.util.Map<JsonNode, java.util.List<JsonNode>> carrierOccurrences = new java.util.IdentityHashMap<>();
        final java.util.Map<JsonNode, String> runOfMessage = new java.util.IdentityHashMap<>();
        final java.util.Set<String> blockedRuns = new java.util.HashSet<>();
    }

    private ObjectNode apply(ObjectNode context, ContextEvent event, ReplayState replay) {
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
                setWorkspaceAndUser(context, payload);
                setEpoch(context, payload);
            }
            case "prompt.admitted" -> addMessage(context, payload, "human", sequence);
            case "llm.token" -> addMessage(context, payload, "ai", sequence);
            // PLAN-294 M1: durable assistant reply (decision #2/#6) — same
            // projection shape as llm.token so snapshots carry the AI side of
            // the conversation for history assembly and compaction.
            case "assistant.responded" -> {
                if (carrier) {
                    addNativeCarrier(context, payload, runId, sequence, replay);
                } else {
                    addMessage(context, payload, "ai", sequence);
                }
            }
            // PLAN-0381 T1.3 (contract §6): assistant tool-call declarations
            // join history so tool results pair by call id, never by adjacency.
            case "tool.called" -> addToolCalled(context, payload, runId, replay);
            // PLAN-0381 T1.3 (contract §3): shape-based result read — B1 fix,
            // object/array results must never collapse to an empty string.
            case "tool.result" -> addToolResult(context, payload, sequence, runId, replay);
            // PLAN-0340: source updates replace the epoch L1 slot; they must not
            // append into messages (old path was truncated by HISTORY_LIMIT).
            case "context.source_changed" -> applySourceChanged(context, payload);
            case "context.env_updated" -> applyEnvUpdated(context, payload);
            case "epoch.started", "epoch.replaced" -> setEpoch(context, payload);
            case "runtime.state_cleared" -> clearRuntimeState(context);
            case "session.forked" -> recordFork(context, payload, replay);
            case "compaction.applied", "compaction.manual_applied" -> applyCompaction(context, payload);
            // PLAN-0341 T1.2: prune tombstones are durable anti-resurrection facts.
            case "context.prune" -> applyPrune(context, payload, replay);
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
        emptyContextSlots(context);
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
        // PLAN-0416 T2.2: origin event sequence keeps prune targeting precise;
        // equal content in different events stays independently addressable.
        putSequence(message, sequence);
        String callId = pairingField(payload, "toolCallId", "call_id");
        if (!callId.isBlank()) {
            message.put("tool_call_id", callId);
        }
        ArrayNode messages = (ArrayNode) context.get("messages");
        messages.add(message);
    }

    /** One native suffix replaces only its correlated Run's projected ai/tool facts. */
    private void addNativeCarrier(ObjectNode context, ObjectNode payload, String runId, long sequence, ReplayState replay) {
        if (runId == null || runId.isBlank()) {
            throw new IllegalArgumentException("Native carrier requires existing Run correlation");
        }
        ArrayNode messages = (ArrayNode) context.get("messages");
        var replaced = replay.runMessages.computeIfAbsent(runId, ignored -> new java.util.ArrayList<>());
        java.util.Set<String> hashes = new java.util.HashSet<>();
        java.util.List<JsonNode> occurrences = new java.util.ArrayList<>();
        boolean removed = replay.blockedRuns.contains(runId);
        for (JsonNode previous : replaced) {
            hashes.add(sha256Hex(previous.path("content").asText("")));
            hashes.addAll(replay.carrierHashes.getOrDefault(previous, java.util.Set.of()));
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
        // A prior prune/compaction is irreversible, including a late final carrier.
        if (removed) {
            replay.blockedRuns.add(runId);
            return;
        }
        ObjectNode source = (ObjectNode) payload.get("message");
        ObjectNode message = objectMapper.createObjectNode();
        message.put("role", "ai");
        message.put("content", source.path("content").asText(""));
        putSequence(message, sequence);
        String apiTypeId = source.path("apiTypeId").asText("");
        JsonNode nativeRecords = source.get("nativeRecords");
        hashes.addAll(nativeToolOutputHashes(apiTypeId, nativeRecords));
        message.set("apiTypeId", source.get("apiTypeId").deepCopy());
        message.set("apiTypeVersion", source.get("apiTypeVersion").deepCopy());
        message.set("nativeRecords", maskNativeToolOutputs(apiTypeId, nativeRecords));
        messages.add(message);
        replaced.add(message);
        replay.carrierHashes.put(message, hashes);
        replay.carrierOccurrences.put(message, occurrences);
        replay.runOfMessage.put(message, runId);
    }

    // ------------------------------------------------------------------
    // PLAN-0381 M1 — cross-language contract (Agent evidence/m1-contract.md).
    // Python mirrors: interfaces/context.py (bound_tool_arguments,
    // parse_tool_result, apply_event) and langgraph_runner mapping rules.
    // ------------------------------------------------------------------

    /** ARG/preview bounds (contract §4): Python slices by code point; Java
     * slices UTF-16 units with a surrogate-pair guard so a surrogate pair is
     * never split. */
    private static final int ARG_LIMIT = 4096;
    private static final int ARG_PREFIX_CHARS = 4000;
    private static final int JSON_PREVIEW_LIMIT = 4096;
    private static final String JSON_TRUNCATED_SUFFIX = "...[truncated]";
    /** Historical tool bodies are untrusted unless a reader can prove a current schema match. */
    private static final String UNSAFE_TOOL_RESULT_PLACEHOLDER =
            "Tool result withheld from durable history because no checkpoint-safe output schema is registered.";
    private static final String CREDENTIAL_RESULT_PLACEHOLDER =
            "<credential variable token; five minute TTL>";

    /** Contract §3 dual-read: v2 camelCase payload keys fall back to legacy. */
    private static String pairingField(ObjectNode payload, String v2Key, String legacyKey) {
        JsonNode value = payload.get(v2Key);
        if (value == null || value.isNull() || value.asText("").isBlank()) {
            value = payload.get(legacyKey);
        }
        return value == null || value.isNull() ? "" : value.asText("");
    }

    private static String utf16SafeCut(String value, int limit) {
        if (value.length() <= limit) {
            return value;
        }
        int cut = limit;
        if (cut > 0 && Character.isHighSurrogate(value.charAt(cut - 1))) {
            cut--;
        }
        return value.substring(0, cut);
    }

    /** Marker objects must themselves serialize ≤ ARG_LIMIT: the prefix is a
     * JSON string value, so escaping inflates it (\\ ×2, controls up to ×6)
     * past the frozen limit (review P1-1 — Python {@code _fit_marker_payload}
     * mirrors this). Shrink iteratively by the observed ratio. */
    private static ObjectNode shrinkMarker(ObjectNode marker, String textKey) {
        for (int i = 0; i < 8 && marker.toString().length() > ARG_LIMIT; i++) {
            String text = marker.get(textKey).asText("");
            if (text.isEmpty()) {
                break;
            }
            int dumped = marker.toString().length();
            int keep = Math.max(16, (int) ((long) text.length() * ARG_LIMIT / dumped));
            if (keep >= text.length()) {
                keep = text.length() - 1;
            }
            // 收缩切点同样不得劈开代理对（contract §4，与 utf16SafeCut 同规则）。
            if (keep > 0 && Character.isHighSurrogate(text.charAt(keep - 1))) {
                keep--;
            }
            if (keep < 1) {
                break;
            }
            marker.put(textKey, text.substring(0, keep));
        }
        return marker;
    }

    /** Contract §4: complete raw arguments bounded by the frozen 4096 limit —
     * truncation replaces the object with an explicit marker, never an
     * in-place value rewrite. */
    private JsonNode boundArguments(JsonNode raw) {
        if (raw == null || raw.isNull()) {
            return objectMapper.createObjectNode();
        }
        JsonNode object = raw;
        if (!raw.isObject()) {
            ObjectNode wrapped = objectMapper.createObjectNode();
            wrapped.put("_raw", raw.isTextual() ? raw.asText() : raw.toString());
            object = wrapped;
        }
        String serialized = object.toString();
        if (serialized.length() <= ARG_LIMIT) {
            return object;
        }
        if (!raw.isObject()) {
            ObjectNode out = objectMapper.createObjectNode();
            out.put("_raw", utf16SafeCut(raw.isTextual() ? raw.asText() : raw.toString(), ARG_PREFIX_CHARS));
            out.put("__xihe_truncated__", true);
            return shrinkMarker(out, "_raw");
        }
        ObjectNode marker = objectMapper.createObjectNode();
        marker.put("__xihe_truncated__", true);
        marker.put("__chars__", serialized.length());
        marker.put("__prefix__", utf16SafeCut(serialized, ARG_PREFIX_CHARS));
        return shrinkMarker(marker, "__prefix__");
    }

    private ObjectNode toolCallEntry(String callId, String toolName, JsonNode arguments) {
        ObjectNode entry = objectMapper.createObjectNode();
        entry.put("call_id", callId);
        entry.put("tool_name", toolName);
        entry.set("arguments", arguments);
        return entry;
    }

    private static boolean isToolResult(JsonNode message) {
        return message != null && message.isObject()
                && "tool".equals(message.path("role").asText(""));
    }

    /**
     * PLAN-0381 T3.5 / m3-contract §3 idempotency: the projection is rebuilt
     * from the event log on every read (no cross-request state), so the
     * duplicate checks are linear scans over the current messages — the
     * accepted O(events×messages) cost of the contract.
     */
    private static boolean hasDeclarationFor(ArrayNode messages, String callId, String runId, ReplayState replay) {
        for (JsonNode message : messages) {
            if (runId != null && !runId.equals(replay.runOfMessage.get(message))) {
                continue;
            }
            if (!"ai".equals(message.path("role").asText(""))) {
                continue;
            }
            JsonNode toolCalls = message.get("tool_calls");
            if (toolCalls == null || !toolCalls.isArray()) {
                continue;
            }
            for (JsonNode toolCall : toolCalls) {
                if (callId.equals(toolCall.path("call_id").asText(""))) {
                    return true;
                }
            }
        }
        return false;
    }

    /** m3-contract §3: first-wins — a replayed {@code tool.result} repeats one fact. */
    private static boolean hasResultFor(ArrayNode messages, String callId, String runId, ReplayState replay) {
        for (JsonNode message : messages) {
            if ((runId == null || runId.equals(replay.runOfMessage.get(message)))
                    && isToolResult(message) && callId.equals(message.path("tool_call_id").asText(""))) {
                return true;
            }
        }
        return false;
    }

    /**
     * PLAN-0381 T1.3 / contract §6: assistant tool-call declarations join the
     * projected history; consecutive declarations merge into ONE ai message.
     * A payload without a resolvable call id must not fabricate a pair — it
     * degrades to an explicit ai text fact (the snapshot never emits
     * {@code system}: buildForkSeed only accepts human/ai/tool roles).
     */
    private void addToolCalled(ObjectNode context, ObjectNode payload, String runId, ReplayState replay) {
        String callId = pairingField(payload, "toolCallId", "call_id");
        String toolName = pairingField(payload, "toolName", "tool_name");
        JsonNode rawArguments = payload.hasNonNull("arguments") ? payload.get("arguments") : payload.get("tool_input");
        JsonNode arguments = boundArguments(rawArguments);
        ArrayNode messages = (ArrayNode) context.get("messages");
        if (callId.isBlank()) {
            String name = toolName.isBlank() ? "unknown" : toolName;
            ObjectNode fact = objectMapper.createObjectNode();
            fact.put("role", "ai");
            fact.put("content", "[unpaired tool call: " + name + "] " + arguments.toString());
            fact.put("degraded", true);
            messages.add(fact);
            return;
        }
        // m3-contract §3: a declaration already present for this call id wins —
        // no second ref, no second message (degraded payloads carry no id and
        // are never deduplicated).
        if (hasDeclarationFor(messages, callId, runId, replay)) {
            logger.info("[LIFECYCLE] service=cp event=duplicate_declaration_ignored toolCallId={}", callId);
            return;
        }
        if (!messages.isEmpty()) {
            JsonNode last = messages.get(messages.size() - 1);
            if ((runId == null || runId.equals(replay.runOfMessage.get(last)))
                    && last.isObject() && "ai".equals(last.path("role").asText())) {
                JsonNode existing = last.get("tool_calls");
                if (existing != null && existing.isArray() && !existing.isEmpty()) {
                    ((ArrayNode) existing).add(toolCallEntry(callId, toolName, arguments));
                    return;
                }
            }
        }
        ObjectNode message = objectMapper.createObjectNode();
        message.put("role", "ai");
        message.put("content", "");
        ArrayNode calls = objectMapper.createArrayNode();
        calls.add(toolCallEntry(callId, toolName, arguments));
        message.set("tool_calls", calls);
        messages.add(message);
    }

    /** Whitelist passthrough for object results (contract §3): only bounded
     * preview metadata fields move onto the projected message. */
    private void putResultWhitelist(ObjectNode message, ObjectNode result) {
        if (result.path("truncated").asBoolean(false)) {
            message.put("truncated", true);
        }
        JsonNode artifactRef = result.hasNonNull("artifactRef") ? result.get("artifactRef") : result.get("artifact_ref");
        if (artifactRef != null && !artifactRef.asText("").isBlank()) {
            message.put("artifact_ref", artifactRef.asText(""));
        }
        JsonNode sizeBytes = result.get("sizeBytes");
        if (sizeBytes != null && sizeBytes.isIntegralNumber()) {
            message.put("size_bytes", sizeBytes.asLong());
        }
        JsonNode errorCode = result.hasNonNull("errorCode") ? result.get("errorCode") : result.get("error_code");
        if (errorCode != null && !errorCode.asText("").isBlank()) {
            message.put("error_code", errorCode.asText(""));
        }
    }

    /** Contract §3 rule 5: content-less objects/arrays normalize to a bounded
     * JSON preview; the cut is explicit (truncated + legacy_normalized). */
    private void putBoundedJsonPreview(ObjectNode message, JsonNode value) {
        String serialized = value.toString();
        if (serialized.length() <= JSON_PREVIEW_LIMIT) {
            message.put("content", serialized);
            return;
        }
        message.put("content", utf16SafeCut(serialized, JSON_PREVIEW_LIMIT - JSON_TRUNCATED_SUFFIX.length()) + JSON_TRUNCATED_SUFFIX);
        message.put("truncated", true);
    }

    /**
     * PLAN-0381 T1.3 / contract §3 result-shape table (B1 fix): string,
     * object-with-content, object-with-preview (M2 reader-first), else bounded
     * JSON + legacy marker. An empty string is a legitimate result and is
     * still projected (V12) — it is never dropped.
     */
    /**
     * PLAN-0628 M2b note: this is the second place a tool result could reach durable history
     * ({@code acquire_credential} is handled the same way on both sides). Unlike that tool, a
     * {@code skill_read} body needs <b>no branch here</b>: the projection withholds every result
     * unconditionally, so the body cannot appear in the projected context at all — a strictly
     * tighter ceiling than the hash/length/preview record
     * {@code ContextEventPayloadSafety} keeps for the event payload. Adding a preview branch here
     * would only widen it.
     */
    private void putResultContent(ObjectNode message, JsonNode result) {
        message.put("content", UNSAFE_TOOL_RESULT_PLACEHOLDER);
    }

    private void addToolResult(ObjectNode context, ObjectNode payload, long sequence, String runId, ReplayState replay) {
        String callId = pairingField(payload, "toolCallId", "call_id");
        String toolName = pairingField(payload, "toolName", "tool_name");
        ArrayNode messages = (ArrayNode) context.get("messages");
        // m3-contract §3: first-wins on the call id — a replayed event is the
        // same fact, so the first result stays authoritative. A blank/absent
        // id keeps the legacy degraded path (no dedup key to compare).
        if (!callId.isBlank() && hasResultFor(messages, callId, runId, replay)) {
            logger.info("[LIFECYCLE] service=cp event=duplicate_result_ignored toolCallId={}", callId);
            return;
        }
        ObjectNode message = objectMapper.createObjectNode();
        message.put("role", "tool");
        putResultContent(message, payload.get("result"));
        replay.carrierHashes.put(message, resultContentHashes(payload.get("result")));
        putSequence(message, sequence);
        if (callId.isBlank()) {
            message.put("degraded", true);
        } else {
            message.put("tool_call_id", callId);
        }
        if (!toolName.isBlank()) {
            message.put("tool_name", toolName);
        }
        String status = payload.path("status").asText("");
        message.put("status", status.isBlank() ? "completed" : status);
        messages.add(message);
    }

    /** Keep provider-required call/result shape while hiding every historical body. */
    private ArrayNode maskNativeToolOutputs(String apiTypeId, JsonNode records) {
        ArrayNode safe = objectMapper.createArrayNode();
        if (records == null || !records.isArray()) {
            return safe;
        }
        if (!com.cc01cc.p.xihe.cp.provider.ApiTypeShapes.isNativeChat(apiTypeId)) {
            return safe;
        }
        String shape = com.cc01cc.p.xihe.cp.provider.ApiTypeShapes.of(apiTypeId);
        java.util.Set<String> credentialCalls = nativeCredentialCallIds(apiTypeId, records);
        for (JsonNode raw : records) {
            if (!raw.isObject()) {
                continue;
            }
            ObjectNode record = ((ObjectNode) raw).deepCopy();
            if (com.cc01cc.p.xihe.cp.provider.ApiTypeShapes.CHAT_COMPLETIONS.equals(shape)) {
                String role = record.path("role").asText("");
                if (role.equals("tool") || role.equals("function")) {
                    String callId = record.path("tool_call_id").asText(record.path("id").asText(""));
                    record.put("content", credentialCalls.contains(callId)
                            ? CREDENTIAL_RESULT_PLACEHOLDER : UNSAFE_TOOL_RESULT_PLACEHOLDER);
                }
            } else if (com.cc01cc.p.xihe.cp.provider.ApiTypeShapes.ANTHROPIC_MESSAGES.equals(shape)) {
                JsonNode content = record.get("content");
                if (content != null && content.isArray()) {
                    ArrayNode blocks = (ArrayNode) content;
                    for (int i = 0; i < blocks.size(); i++) {
                        JsonNode block = blocks.get(i);
                        if (!block.isObject() || !block.path("type").asText("").equals("tool_result")) {
                            continue;
                        }
                        String callId = block.path("tool_use_id").asText("");
                        String placeholder = credentialCalls.contains(callId)
                                ? CREDENTIAL_RESULT_PLACEHOLDER : UNSAFE_TOOL_RESULT_PLACEHOLDER;
                        ObjectNode masked = ((ObjectNode) block).deepCopy();
                        if (block.path("content").isArray()) {
                            ArrayNode text = objectMapper.createArrayNode();
                            text.add(objectMapper.createObjectNode().put("type", "text").put("text", placeholder));
                            masked.set("content", text);
                        } else {
                            masked.put("content", placeholder);
                        }
                        blocks.set(i, masked);
                    }
                }
            } else if (record.path("type").asText("").equals("function_call_output")) {
                String callId = record.path("call_id").asText("");
                record.put("output", credentialCalls.contains(callId)
                        ? CREDENTIAL_RESULT_PLACEHOLDER : UNSAFE_TOOL_RESULT_PLACEHOLDER);
            }
            safe.add(record);
        }
        return safe;
    }

    private java.util.Set<String> nativeCredentialCallIds(String apiTypeId, JsonNode records) {
        java.util.Set<String> ids = new java.util.HashSet<>();
        String shape = com.cc01cc.p.xihe.cp.provider.ApiTypeShapes.of(apiTypeId);
        for (JsonNode record : records) {
            if (com.cc01cc.p.xihe.cp.provider.ApiTypeShapes.CHAT_COMPLETIONS.equals(shape)) {
                for (JsonNode call : record.path("tool_calls")) {
                    if (call.path("function").path("name").asText("").equals("acquire_credential")) {
                        ids.add(call.path("id").asText(""));
                    }
                }
            } else if (com.cc01cc.p.xihe.cp.provider.ApiTypeShapes.ANTHROPIC_MESSAGES.equals(shape)) {
                for (JsonNode block : record.path("content")) {
                    if (block.path("type").asText("").equals("tool_use")
                            && block.path("name").asText("").equals("acquire_credential")) {
                        ids.add(block.path("id").asText(""));
                    }
                }
            } else if (record.path("type").asText("").equals("function_call")
                    && record.path("name").asText("").equals("acquire_credential")) {
                ids.add(record.path("call_id").asText(""));
            }
        }
        return ids;
    }

    /** Original-value hashes stay process-local so old prune tombstones still reconcile. */
    private java.util.Set<String> nativeToolOutputHashes(String apiTypeId, JsonNode records) {
        java.util.Set<String> hashes = new java.util.HashSet<>();
        if (records == null || !records.isArray()) {
            return hashes;
        }
        String shape = com.cc01cc.p.xihe.cp.provider.ApiTypeShapes.of(apiTypeId);
        for (JsonNode record : records) {
            if (com.cc01cc.p.xihe.cp.provider.ApiTypeShapes.CHAT_COMPLETIONS.equals(shape)
                    && (record.path("role").asText("").equals("tool")
                    || record.path("role").asText("").equals("function"))) {
                addTextHash(hashes, record.get("content"));
            } else if (com.cc01cc.p.xihe.cp.provider.ApiTypeShapes.ANTHROPIC_MESSAGES.equals(shape)) {
                for (JsonNode block : record.path("content")) {
                    if (block.path("type").asText("").equals("tool_result")) {
                        addTextHash(hashes, block.get("content"));
                    }
                }
            } else if (com.cc01cc.p.xihe.cp.provider.ApiTypeShapes.RESPONSES.equals(shape)
                    && record.path("type").asText("").equals("function_call_output")) {
                addTextHash(hashes, record.get("output"));
            }
        }
        return hashes;
    }

    private void addTextHash(java.util.Set<String> hashes, JsonNode value) {
        if (value == null || value.isNull()) {
            return;
        }
        if (value.isTextual()) {
            hashes.add(sha256Hex(value.asText()));
        } else if (value.isArray()) {
            for (JsonNode item : value) {
                JsonNode text = item.has("text") ? item.get("text") : item.get("content");
                if (text != null && text.isTextual()) {
                    hashes.add(sha256Hex(text.asText()));
                }
            }
        }
    }

    private java.util.Set<String> resultContentHashes(JsonNode result) {
        java.util.Set<String> hashes = new java.util.HashSet<>();
        String content;
        if (result == null || result.isNull()) {
            content = "";
        } else if (result.isTextual()) {
            content = result.asText();
        } else if (result.isObject() && result.path("content").isTextual()) {
            content = result.path("content").asText();
        } else if (result.isObject() && result.path("preview").isTextual()) {
            content = result.path("preview").asText();
        } else {
            ObjectNode bounded = objectMapper.createObjectNode();
            putBoundedJsonPreview(bounded, result);
            content = bounded.path("content").asText("");
        }
        hashes.add(sha256Hex(content));
        return hashes;
    }

    private void emptyContextSlots(ObjectNode context) {
        ObjectNode epoch = objectMapper.createObjectNode();
        epoch.put("epoch_id", "");
        epoch.put("source_hash", "");
        epoch.put("summary_hash", "");
        epoch.put("l1_root_id", "");
        epoch.set("system_messages", objectMapper.createArrayNode());
        epoch.set("l1_sources", objectMapper.createArrayNode());
        epoch.put("l1_rendered", "");
        epoch.set("sources", objectMapper.createArrayNode());
        epoch.set("env_roots", objectMapper.createObjectNode());
        context.set("epoch", epoch);
    }

    private void setEpoch(ObjectNode context, ObjectNode payload) {
        ObjectNode epoch = objectMapper.createObjectNode();
        if (payload.has("epoch_id")) {
            epoch.put("epoch_id", payload.path("epoch_id").asText());
        }
        if (payload.has("baseline_hash")) {
            // Legacy field maps to source_hash for old epoch.started events.
            epoch.put("source_hash", payload.path("baseline_hash").asText());
            epoch.put("summary_hash", payload.path("baseline_hash").asText());
        }
        if (payload.has("source_hash")) {
            epoch.put("source_hash", payload.path("source_hash").asText());
        }
        if (payload.has("summary_hash")) {
            epoch.put("summary_hash", payload.path("summary_hash").asText());
        }
        ArrayNode systemMessages = objectMapper.createArrayNode();
        if (payload.has("system_messages") && payload.get("system_messages").isArray()) {
            payload.get("system_messages").forEach(node -> systemMessages.add(node.asText()));
        }
        epoch.set("system_messages", systemMessages);
        ArrayNode l1Sources = objectMapper.createArrayNode();
        if (payload.has("l1_sources") && payload.get("l1_sources").isArray()) {
            payload.get("l1_sources").forEach(l1Sources::add);
        }
        epoch.set("l1_sources", l1Sources);
        epoch.put("l1_rendered", payload.path("l1_rendered").asText(""));
        // PLAN-0382: restore state/fact keys when an epoch payload carries them
        // (additive; absent keys keep the spec §5 legacy inference).
        for (String field : java.util.List.of(
                "l1_status", "l1_root_id", "env_status", "env_cwd", "env_platform", "env_shell",
                "env_observed_at")) {
            if (payload.has(field)) {
                epoch.set(field, payload.get(field));
            }
        }
        if (payload.has("env_roots") && payload.get("env_roots").isObject()) {
            epoch.set("env_roots", payload.get("env_roots").deepCopy());
        }
        ArrayNode sources = objectMapper.createArrayNode();
        if (payload.has("snapshot") && payload.get("snapshot").has("sources")) {
            payload.get("snapshot").get("sources").forEach(sources::add);
        }
        epoch.set("sources", sources);
        context.set("epoch", epoch);
    }

    /** PLAN-0340 T1.5/T1.4: replace L1 slot only; preserve SUM (system_messages / summary_hash). */
    private void applySourceChanged(ObjectNode context, ObjectNode payload) {
        ObjectNode epoch = (ObjectNode) context.get("epoch");
        if (epoch == null) {
            epoch = objectMapper.createObjectNode();
            epoch.put("epoch_id", "");
            epoch.put("source_hash", "");
            epoch.put("summary_hash", "");
            epoch.set("system_messages", objectMapper.createArrayNode());
            epoch.set("l1_sources", objectMapper.createArrayNode());
            epoch.put("l1_rendered", "");
            epoch.set("sources", objectMapper.createArrayNode());
            context.set("epoch", epoch);
        }
        String status = payload.path("status").asText("updated");
        String hash = payload.path("source_hash").asText("");
        // PLAN-0382 (spec §3/§5): canonical l1_status — prefer the new key, else
        // derive from the legacy emission vocabulary so replaying old events
        // yields the frozen enum without rewriting history.
        String l1Status = resolveL1Status(payload, status);
        boolean clearSlot = L1_CLEAR_STATUSES.contains(l1Status);
        if (clearSlot) {
            epoch.put("source_hash", "");
            epoch.put("l1_rendered", "");
            ((ArrayNode) epoch.get("l1_sources")).removeAll();
            // PLAN-0382/BL-48: a cleared slot must also drop the legacy
            // `sources` array — otherwise replay can fall back to it unmarked.
            ((ArrayNode) epoch.get("sources")).removeAll();
        } else {
            epoch.put("source_hash", hash);
            epoch.put("l1_rendered", payload.path("rendered_text").asText(""));
            ArrayNode l1 = (ArrayNode) epoch.get("l1_sources");
            if (l1 == null) {
                l1 = objectMapper.createArrayNode();
                epoch.set("l1_sources", l1);
            }
            l1.removeAll();
            if (payload.has("l1_sources") && payload.get("l1_sources").isArray()) {
                payload.get("l1_sources").forEach(l1::add);
            } else if (payload.has("sources") && payload.get("sources").isArray()) {
                payload.get("sources").forEach(l1::add);
            }
        }
        if (payload.hasNonNull("root_id")) {
            epoch.put("l1_root_id", payload.path("root_id").asText());
        } else if (payload.hasNonNull("working_root_id")) {
            epoch.put("l1_root_id", payload.path("working_root_id").asText());
        }
        if (l1Status != null) {
            epoch.put("l1_status", l1Status);
        }
        // Dual-write metadata for U1 without inventing a new projection root key.
        ObjectNode meta = (ObjectNode) context.get("metadata");
        ObjectNode sourcesMeta = objectMapper.createObjectNode();
        sourcesMeta.put("status", status);
        sourcesMeta.put("source_hash", hash);
        if (epoch.hasNonNull("l1_root_id")) {
            sourcesMeta.put("root_id", epoch.path("l1_root_id").asText());
        }
        sourcesMeta.put("updated_at", Instant.now().toString());
        meta.set("context_sources", sourcesMeta);
    }

    /** PLAN-0382 spec §3/§5: new key wins; legacy events map created/updated→ok, failed→failed. */
    private static String resolveL1Status(ObjectNode payload, String legacyStatus) {
        if (payload.hasNonNull("l1_status")) {
            String value = payload.get("l1_status").asText();
            if (!value.isBlank()) {
                return value;
            }
        }
        return switch (legacyStatus) {
            case "created", "updated" -> "ok";
            case "failed", "missing", "unavailable", "unknown" -> legacyStatus;
            default -> null; // unchanged/absent: leave the key unwritten (legacy inference).
        };
    }

    /** Statuses that clear the L1 slot (fail-closed family, spec §3). */
    private static final java.util.Set<String> L1_CLEAR_STATUSES =
            java.util.Set.of("failed", "missing", "unavailable");

    private void applyEnvUpdated(ObjectNode context, ObjectNode payload) {
        ObjectNode epoch = (ObjectNode) context.get("epoch");
        if (epoch == null) {
            emptyContextSlots(context);
            epoch = (ObjectNode) context.get("epoch");
        }
        if (payload.has("env_roots") && payload.get("env_roots").isObject()) {
            epoch.set("env_roots", payload.get("env_roots").deepCopy());
        }
        String rootId = payload.path("root_id").asText("");
        String workingRootId = payload.path("working_root_id").asText("");
        boolean workingProjection = rootId.isBlank()
                || workingRootId.isBlank()
                || rootId.equals(workingRootId);
        if (workingProjection) {
            epoch.put("env_branch", payload.path("branch").asText(""));
            epoch.put("env_head", payload.path("head").asText(""));
            epoch.put("env_is_repository", payload.path("is_repository").asBoolean(false));
            // PLAN-0382 (additive): status/observation + Runtime-reported env facts.
            // Old events lack these keys → keys stay unwritten → readers apply the
            // spec §5 legacy table (no env_status → unknown).
            copyEnvFact(payload, epoch, "env_status");
            copyEnvFact(payload, epoch, "env_cwd");
            copyEnvFact(payload, epoch, "env_platform");
            copyEnvFact(payload, epoch, "env_shell");
            copyEnvFact(payload, epoch, "env_observed_at");
        }
    }

    private static void copyEnvFact(ObjectNode payload, ObjectNode epoch, String field) {
        if (payload.has(field)) {
            epoch.set(field, payload.get(field));
        }
    }

    private void setWorkspaceAndUser(ObjectNode context, ObjectNode payload) {
        if (payload.has("workspace_id")) {
            context.put("workspace_id", payload.path("workspace_id").asText());
        }
        if (payload.has("user_id")) {
            context.put("user_id", payload.path("user_id").asText());
        }
    }

    private void clearRuntimeState(ObjectNode context) {
        context.set("runtime_state", objectMapper.createObjectNode());
    }

    private void recordFork(ObjectNode context, ObjectNode payload, ReplayState replay) {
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
            // PLAN-0381 T3.1 / m3-contract §2.2: whole-object copy — the
            // projection's pairing fields (tool_calls / tool_call_id /
            // tool_name / status / truncated / artifact_ref / size_bytes /
            // error_code / degraded / legacy_normalized / pruned) must reach
            // the child unchanged. No field whitelist; the role/content checks
            // above stay fail-closed.
            ObjectNode message = objectMapper.createObjectNode();
            for (String field : sourceMessage.propertyNames()) {
                message.set(field, sourceMessage.get(field));
            }
            java.util.Set<String> historicalHashes = new java.util.HashSet<>();
            if (role.equals("tool")) {
                historicalHashes.add(sha256Hex(sourceMessage.path("content").asText("")));
                message.put("content", sourceMessage.path("tool_name").asText("").equals("acquire_credential")
                        ? CREDENTIAL_RESULT_PLACEHOLDER : UNSAFE_TOOL_RESULT_PLACEHOLDER);
                for (String sensitive : List.of("artifact_ref", "artifact_status", "size_bytes", "truncated", "error_code")) {
                    message.remove(sensitive);
                }
            }
            if (sourceMessage.has("nativeRecords")) {
                String apiTypeId = sourceMessage.path("apiTypeId").asText("");
                historicalHashes.addAll(nativeToolOutputHashes(apiTypeId, sourceMessage.get("nativeRecords")));
                message.set("nativeRecords", maskNativeToolOutputs(apiTypeId, sourceMessage.get("nativeRecords")));
            }
            if (!historicalHashes.isEmpty()) {
                replay.carrierHashes.put(message, historicalHashes);
            }
            messages.add(message);
        }
        context.set("messages", messages);
        clearRuntimeState(context);

        ObjectNode epoch = (ObjectNode) context.get("epoch");
        if (epoch == null) {
            emptyContextSlots(context);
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

    /**
     * PLAN-0341 T1.2 (I5 anti-resurrection): apply prune tombstones in-place.
     * Matching tool messages are replaced with the placeholder so replay or a
     * changed window constant cannot resurrect the original content.
     * Precise tombstones preserve sequence/call-id pairs; hashes are legacy-only.
     */
    private void applyPrune(ObjectNode context, ObjectNode payload, ReplayState replay) {
        if (!payload.has("tombstones") || !payload.get("tombstones").isArray()) {
            return;
        }
        ArrayNode messages = (ArrayNode) context.get("messages");
        if (messages == null || messages.isEmpty()) {
            return;
        }
        java.util.List<JsonNode> preciseTargets = new java.util.ArrayList<>();
        java.util.Set<String> legacyHashes = new java.util.HashSet<>();
        for (var tombstone : payload.get("tombstones")) {
            long sequence = tombstone.path("sequence").asLong(0L);
            String callId = tombstone.path("tool_call_id").asText("");
            if (sequence > 0L || !callId.isBlank()) {
                preciseTargets.add(tombstone);
            }
            String hash = tombstone.path("content_hash").asText("");
            if (!hash.isBlank()) {
                legacyHashes.add(hash);
            }
        }
        boolean precise = !preciseTargets.isEmpty();
        if (precise) {
            // A precise target inside a run's replaced set makes that run's
            // native carrier irreversibly pruned, matching the hash path's
            // pruned-marker rule: the run must never resurrect later.
            for (var entry : replay.runMessages.entrySet()) {
                if (entry.getValue().stream()
                        .anyMatch(node -> matchesPrecise(node, preciseTargets, replay))) {
                    replay.blockedRuns.add(entry.getKey());
                }
            }
        } else if (legacyHashes.isEmpty()) {
            return;
        }
        int replaced = 0;
        for (int i = 0; i < messages.size(); i++) {
            var node = messages.get(i);
            if (!node.isObject()) {
                continue;
            }
            boolean carrierNode = node.has("nativeRecords");
            if (!precise && !carrierNode && !"tool".equals(node.path("role").asText(""))) {
                continue;
            }
            boolean hit = precise
                    ? matchesPrecise(node, preciseTargets, replay)
                    : matchesLegacy(node, legacyHashes, replay);
            if (!hit) {
                continue;
            }
            String runId = replay.runOfMessage.get(node);
            if (runId != null) {
                replay.blockedRuns.add(runId);
            }
            if (carrierNode) {
                messages.remove(i--);
                replaced++;
                continue;
            }
            if (!"tool".equals(node.path("role").asText(""))) {
                // Precise targeting may name a non-tool fact; the legacy hash
                // path only ever matched tool results.
                if (precise) {
                    messages.remove(i--);
                    replaced++;
                }
                continue;
            }
            String content = node.path("content").asText("");
            // Already a placeholder — leave it.
            if (content.isBlank() || content.startsWith("[old tool result")) {
                continue;
            }
            ((ObjectNode) node).put("content", "[old tool result cleared]");
            ((ObjectNode) node).put("pruned", true);
            replaced++;
        }
        if (replaced > 0) {
            logger.info("Applied prune tombstones: replaced={} precise={} targets={} legacyHashes={}",
                    replaced, precise, preciseTargets.size(), legacyHashes.size());
        }
    }

    /**
     * PLAN-0416 T2.2: sequence identifies an occurrence; an optional call id
     * must agree. Only a target without sequence falls back to call id.
     */
    private static boolean matchesPrecise(JsonNode node, java.util.List<JsonNode> targets, ReplayState replay) {
        return matchesOccurrence(node, targets)
                || replay.carrierOccurrences.getOrDefault(node, List.of()).stream()
                .anyMatch(occurrence -> matchesOccurrence(occurrence, targets));
    }

    private static boolean matchesOccurrence(JsonNode node, java.util.List<JsonNode> targets) {
        long sequence = node.path("sequence").asLong(0L);
        String callId = node.path("tool_call_id").asText("");
        for (JsonNode target : targets) {
            long targetSequence = target.path("sequence").asLong(0L);
            String targetCallId = target.path("tool_call_id").asText("");
            if (targetSequence > 0L) {
                if (sequence == targetSequence && (targetCallId.isBlank() || targetCallId.equals(callId))) {
                    return true;
                }
            } else if (!targetCallId.isBlank() && targetCallId.equals(callId)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Numbers round-trip as IntNode when they fit: writing the smallest node
     * type keeps live projections equal to re-projected (stored) ones.
     */
    private static void putSequence(ObjectNode message, long sequence) {
        if (sequence <= Integer.MAX_VALUE) {
            message.put("sequence", (int) sequence);
        } else {
            message.put("sequence", sequence);
        }
    }

    /**
     * Legacy tombstones (written before PLAN-0416) carry only content hashes;
     * they stay replayable but are never produced by new prune writes.
     */
    private static boolean matchesLegacy(JsonNode node, java.util.Set<String> legacyHashes, ReplayState replay) {
        java.util.Set<String> hashes = new java.util.HashSet<>(
                replay.carrierHashes.getOrDefault(node, java.util.Set.of()));
        hashes.add(sha256Hex(node.path("content").asText("")));
        return hashes.stream().anyMatch(legacyHashes::contains);
    }

    private static String sha256Hex(String data) {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(data.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * PLAN-0341 T1.4 (V4): compaction writes SUM only. The summary lives in
     * {@code epoch.system_messages} + {@code summary_hash}; {@code messages}
     * is truncated to the keep-recent tail and never receives the summary
     * (the old double-write put it at risk of the 20-item fuse, duplicate
     * injection, and order drift). L1 / sources are preserved (PLAN-0340).
     */
    private void applyCompaction(ObjectNode context, ObjectNode payload) {
        if (payload.has("summary")) {
            ArrayNode messages = (ArrayNode) context.get("messages");
            if (messages != null) {
                int size = messages.size();
                int keepFrom = Math.max(0, size - ContextService.KEEP_RECENT_MESSAGES);
                // PLAN-0381 T3.1 / m3-contract §2.1 pair-preserving fuse (same
                // rule as Agent _align_truncation_start): the keep-recent window
                // must never begin on a tool result whose declaration was cut —
                // walk the cut point back over leading tool results so the
                // declaration and its results stay in the window together.
                // Walk-back may push kept past KEEP_RECENT_MESSAGES by the
                // walked-back declaration side (registered in contract §6).
                while (keepFrom > 0 && isToolResult(messages.get(keepFrom))) {
                    keepFrom--;
                }
                ArrayNode kept = objectMapper.createArrayNode();
                for (int i = keepFrom; i < size; i++) {
                    kept.add(messages.get(i));
                }
                context.set("messages", kept);
            }
        }
        // PLAN-0340: compaction writes SUM only; must not wipe L1 (source_hash / l1_*).
        ObjectNode epoch = (ObjectNode) context.get("epoch");
        if (epoch == null) {
            epoch = objectMapper.createObjectNode();
            epoch.put("epoch_id", "");
            epoch.put("source_hash", "");
            epoch.put("summary_hash", "");
            epoch.set("system_messages", objectMapper.createArrayNode());
            epoch.set("l1_sources", objectMapper.createArrayNode());
            epoch.put("l1_rendered", "");
            epoch.set("sources", objectMapper.createArrayNode());
            context.set("epoch", epoch);
        }
        String epochId = payload.path("contextEpoch").asText("");
        if (!epochId.isBlank()) {
            epoch.put("epoch_id", epochId);
        }
        epoch.put("summary_hash", payload.path("summaryHash").asText(""));
        ArrayNode systemMessages = (ArrayNode) epoch.get("system_messages");
        if (systemMessages == null) {
            systemMessages = objectMapper.createArrayNode();
            epoch.set("system_messages", systemMessages);
        }
        systemMessages.removeAll();
        systemMessages.add("Conversation summary of compacted history:");
        systemMessages.add(payload.path("summary").asText(""));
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
