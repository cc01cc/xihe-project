package com.cc01cc.p.xihe.cp.context.service;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.DbLockTimeout;
import com.cc01cc.p.xihe.cp.context.EventTypeTaxonomy;
import com.cc01cc.p.xihe.cp.context.entity.ContextEvent;
import com.cc01cc.p.xihe.cp.context.repository.EventStoreRepository;
import com.cc01cc.p.xihe.cp.chat.service.BranchPathService;
import com.cc01cc.p.xihe.cp.chat.service.SessionLockService;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Service
public class EventStoreService {
    private static final Logger logger = LoggerFactory.getLogger(EventStoreService.class);
    private final EventStoreRepository eventStoreRepository;
    private final SessionLockService sessionLockService;
    private final ObjectMapper objectMapper;
    private final DbLockTimeout dbLockTimeout;
    private final BranchPathService branchPathService;
    @org.springframework.beans.factory.annotation.Autowired
    private com.cc01cc.p.xihe.cp.provider.ApiInputTypeService apiTypes;
    public EventStoreService(EventStoreRepository eventStoreRepository,
                             SessionLockService sessionLockService,
                             ObjectMapper objectMapper,
                             DbLockTimeout dbLockTimeout,
                             BranchPathService branchPathService) {
        this.eventStoreRepository = eventStoreRepository;
        this.sessionLockService = sessionLockService;
        this.objectMapper = objectMapper;
        this.dbLockTimeout = dbLockTimeout;
        this.branchPathService = branchPathService;
    }
    private void lockSessionForSequence(UUID sessionId) {
        sessionLockService.lockRow(sessionId);
    }
    @Transactional
    public ContextEvent append(String sessionId, String workspaceId, String userId,
                               String eventType, Object payload) {
        return append(sessionId, workspaceId, userId, eventType, payload, null);
    }
    @Transactional
    public ContextEvent append(String sessionId, String workspaceId, String userId,
                               String eventType, Object payload, String correlationId) {
        return append(sessionId, workspaceId, userId, eventType, payload, correlationId, null);
    }
    private void requireRegistered(String eventType) {
        if (!EventTypeTaxonomy.isRegistered(eventType)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_EVENT_TYPE",
                    "event type is not registered in the frozen taxonomy: " + eventType);
        }
    }
    @Transactional
    public ContextEvent append(String sessionId, String workspaceId, String userId,
            String eventType, Object payload, String correlationId,
            String branchId) {
        return append(sessionId, workspaceId, userId, eventType, payload, correlationId, branchId, null);
    }
    @Transactional
    public ContextEvent append(String sessionId, String workspaceId, String userId,
            String eventType, Object payload, String correlationId,
            String branchId, String eventId) {
        requireRegistered(eventType);
        validateNativeCarrier(eventType, payload, correlationId);
        dbLockTimeout.apply();
        String effectiveBranch = resolveEffectiveBranch(sessionId, correlationId, branchId);
        String incomingPayloadJson = toJson(payload);
        String payloadJson = toJson(ContextEventPayloadSafety.sanitize(eventType, payload, objectMapper));
        UUID requested = parseEventId(eventId);
        lockSessionForSequence(UUID.fromString(sessionId));
        if (requested != null) {
            var existing = eventStoreRepository.findById(requested);
            if (existing.isPresent()) {
                return sameIdentityOrConflict(existing.get(), sessionId, workspaceId, userId,
                        eventType, payloadJson, incomingPayloadJson, correlationId, effectiveBranch);
            }
        }
        Long nextSequence = getLatestSequence(sessionId) + 1;
        ContextEvent event = new ContextEvent(sessionId, workspaceId, userId, eventType, nextSequence, payloadJson);
        if (requested != null) {
            event.setId(requested);
        }
        event.setCorrelationId(correlationId);
        event.setBranchId(effectiveBranch);
        return eventStoreRepository.save(event);
    }
    private static UUID parseEventId(String eventId) {
        if (eventId == null || eventId.isBlank()) {
            return null;
        }
        String value = eventId.trim();
        if (value.length() == 32 && value.indexOf('-') < 0) {
            value = value.replaceFirst(
                    "(\\p{XDigit}{8})(\\p{XDigit}{4})(\\p{XDigit}{4})(\\p{XDigit}{4})(\\p{XDigit}{12})",
                    "$1-$2-$3-$4-$5");
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "event_id must be a UUID: " + eventId);
        }
    }
    private ContextEvent sameIdentityOrConflict(ContextEvent existing, String sessionId,
            String workspaceId, String userId, String eventType, String payloadJson,
            String incomingPayloadJson,
            String correlationId, String branchId) {
        java.util.List<String> differing = new java.util.ArrayList<>();
        if (!java.util.Objects.equals(existing.getSessionId(), sessionId)) {
            differing.add("sessionId");
        }
        if (!java.util.Objects.equals(existing.getWorkspaceId(), workspaceId)) {
            differing.add("workspaceId");
        }
        if (!java.util.Objects.equals(existing.getUserId(), userId)) {
            differing.add("userId");
        }
        if (!java.util.Objects.equals(existing.getEventType(), eventType)) {
            differing.add("eventType");
        }
        if (!payloadMatches(existing.getPayload(), payloadJson)
                && !payloadMatches(existing.getPayload(), incomingPayloadJson)) {
            differing.add("payload");
        }
        if (!java.util.Objects.equals(existing.getCorrelationId(), correlationId)) {
            differing.add("correlationId");
        }
        if (!java.util.Objects.equals(existing.getBranchId(), branchId)) {
            differing.add("branchId");
        }
        if (!differing.isEmpty()) {
            throw new CpApiException(HttpStatus.CONFLICT, "EVENT_ID_CONFLICT",
                    "event_id already exists with different content or owner: " + String.join(",", differing));
        }
        return existing;
    }
    private boolean payloadMatches(String stored, String incoming) {
        if (stored == null || incoming == null) {
            return java.util.Objects.equals(stored, incoming);
        }
        try {
            return java.util.Objects.equals(objectMapper.readTree(stored), objectMapper.readTree(incoming));
        } catch (tools.jackson.core.JacksonException e) {
            return java.util.Objects.equals(stored, incoming);
        }
    }
    @Transactional
    public List<ContextEvent> appendBatch(String sessionId, String workspaceId, String userId,
                                          List<EventPayload> payloads) {
        for (EventPayload ep : payloads) {
            requireRegistered(ep.eventType());
            validateNativeCarrier(ep.eventType(), ep.payload(), ep.correlationId());
        }
        dbLockTimeout.apply();
        Map<String, String> branchByRun = new HashMap<>();
        for (EventPayload ep : payloads) {
            if (ep.correlationId() != null && !ep.correlationId().isBlank()) {
                branchByRun.computeIfAbsent(ep.correlationId(),
                        runId -> branchPathService.deriveBranchForRun(sessionId, runId));
            }
        }
        lockSessionForSequence(UUID.fromString(sessionId));
        Long nextSequence = getLatestSequence(sessionId) + 1;
        List<ContextEvent> events = new java.util.ArrayList<>();
        List<ContextEvent> fresh = new java.util.ArrayList<>();
        for (EventPayload ep : payloads) {
            String incomingPayloadJson = toJson(ep.payload());
            String payloadJson = toJson(ContextEventPayloadSafety.sanitize(
                    ep.eventType(), ep.payload(), objectMapper));
            boolean runScoped = ep.correlationId() != null && !ep.correlationId().isBlank();
            String branchId = runScoped ? branchByRun.get(ep.correlationId()) : null;
            UUID requested = parseEventId(ep.eventId());
            if (requested != null) {
                var existing = eventStoreRepository.findById(requested);
                if (existing.isPresent()) {
                    events.add(sameIdentityOrConflict(existing.get(), sessionId, workspaceId,
                            userId, ep.eventType(), payloadJson, incomingPayloadJson,
                            ep.correlationId(), branchId));
                    continue;
                }
            }
            ContextEvent event = new ContextEvent(sessionId, workspaceId, userId, ep.eventType(),
                    nextSequence++, payloadJson);
            if (requested != null) {
                event.setId(requested);
            }
            event.setCorrelationId(ep.correlationId());
            event.setBranchId(branchId);
            events.add(event);
            fresh.add(event);
        }
        eventStoreRepository.saveAll(fresh);
        return events;
    }
    @Transactional
    public long deleteSessionEvents(String sessionId) {
        return eventStoreRepository.deleteBySessionId(sessionId);
    }
    @Transactional(readOnly = true)
    public boolean hasEventsForSession(String sessionId) {
        return eventStoreRepository.existsBySessionId(sessionId);
    }
    @Transactional(readOnly = true)
    public List<ContextEvent> read(String sessionId, Long afterSequence) {
        if (afterSequence == null || afterSequence <= 0) {
            return eventStoreRepository.findBySessionIdOrderBySequenceAsc(sessionId);
        }
        return eventStoreRepository.findBySessionIdAndSequenceGreaterThanOrderBySequenceAsc(sessionId, afterSequence);
    }
    @Transactional(readOnly = true)
    public List<ContextEvent> read(String sessionId, Long afterSequence,
                                   BranchPathService.BranchVisibility visibility) {
        List<ContextEvent> events = read(sessionId, afterSequence);
        if (visibility == null) {
            return events;
        }
        return events.stream()
                .filter(event -> visibility.isVisible(event.getBranchId(), event.getSequence()))
                .toList();
    }
    @Transactional(readOnly = true)
    public Long getLatestSequence(String sessionId) {
        Optional<ContextEvent> latest = eventStoreRepository.findTopBySessionIdOrderBySequenceDesc(sessionId);
        return latest.map(ContextEvent::getSequence).orElse(0L);
    }
    @Transactional
    public Long fork(String sourceSessionId, Long atSequence, String newSessionId,
                     String workspaceId, String userId) {
        dbLockTimeout.apply();
        List<ContextEvent> sourceEvents = eventStoreRepository.findBySessionIdAndSequenceGreaterThanOrderBySequenceAsc(
                sourceSessionId, 0L);
        Long latestSequence = 0L;
        for (ContextEvent source : sourceEvents) {
            if (source.getSequence() > atSequence) {
                break;
            }
            ContextEvent copy = new ContextEvent(
                    newSessionId, workspaceId, userId,
                    source.getEventType(), source.getSequence(), sanitizePayloadForCopy(source)
            );
            copy.setCorrelationId(source.getCorrelationId());
            copy.setCausationId(source.getCausationId());
            if (source.getCorrelationId() != null && !source.getCorrelationId().isBlank()) {
                copy.setBranchId(branchPathService.deriveBranchForRun(newSessionId, source.getCorrelationId()));
            }
            eventStoreRepository.save(copy);
            latestSequence = copy.getSequence();
        }
        return latestSequence;
    }
    private String sanitizePayloadForCopy(ContextEvent source) {
        String eventType = source.getEventType();
        if (!List.of("tool.result", "assistant.responded", "context.prune", "session.forked")
                .contains(eventType)) {
            return source.getPayload();
        }
        try {
            JsonNode payload = objectMapper.readTree(source.getPayload());
            return toJson(ContextEventPayloadSafety.sanitize(eventType, payload, objectMapper));
        } catch (JacksonException exception) {
            logger.error("Failed to sanitize copied context event eventType={} sequence={}",
                    eventType, source.getSequence());
            throw new CpApiException(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR",
                    "Context event could not be copied safely");
        }
    }
    private String resolveBranchForCorrelation(String sessionId, String correlationId) {
        if (correlationId == null || correlationId.isBlank()) {
            return null;
        }
        return branchPathService.deriveBranchForRun(sessionId, correlationId);
    }
    private String resolveEffectiveBranch(String sessionId, String correlationId, String branchId) {
        String derived = resolveBranchForCorrelation(sessionId, correlationId);
        boolean explicit = branchId != null && !branchId.isBlank();
        if (derived != null) {
            if (explicit && !derived.equals(branchId)) {
                throw new CpApiException(HttpStatus.CONFLICT, "BRANCH_RUN_MISMATCH",
                        "correlation_id resolves to a different branch than the requested branchId");
            }
            return derived;
        }
        if (explicit) {
            branchPathService.resolveVisibility(sessionId, branchId);
            return branchId;
        }
        return null;
    }
    private void validateNativeCarrier(String eventType, Object payload, String correlationId) {
        if (!"assistant.responded".equals(eventType)) {
            return;
        }
        tools.jackson.databind.JsonNode message = objectMapper.valueToTree(payload).path("message");
        boolean any = message.has("apiTypeId") || message.has("apiTypeVersion") || message.has("nativeRecords");
        if (!any) {
            return;
        }
        if (!message.path("apiTypeId").isTextual() || !message.path("apiTypeVersion").isIntegralNumber()
                || !message.path("apiTypeVersion").canConvertToInt()
                || !message.path("nativeRecords").isArray() || message.path("nativeRecords").isEmpty()
                || correlationId == null || correlationId.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Incomplete native history carrier");
        }
        String type = message.path("apiTypeId").asText();
        int version = message.path("apiTypeVersion").asInt();
        if (!apiTypes.contains(type, version) || !"chat".equals(apiTypes.operation(type, version))) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Native history requires a registered chat Type");
        }
        for (var record : message.path("nativeRecords")) {
            if (!record.isObject()) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Native history records must be objects");
            }
        }
    }
    private String toJson(Object payload) {
        if (payload == null) {
            return "{}";
        }
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JacksonException e) {
            logger.error("Failed to serialize event payload", e);
            return "{}";
        }
    }
    public record EventPayload(String eventId, String eventType, Object payload, String correlationId) {
        public EventPayload(String eventType, Object payload) {
            this(null, eventType, payload, null);
        }
        public EventPayload(String eventType, Object payload, String correlationId) {
            this(null, eventType, payload, correlationId);
        }
    }
}
