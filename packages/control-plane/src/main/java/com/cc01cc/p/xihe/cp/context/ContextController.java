package com.cc01cc.p.xihe.cp.context;

import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.context.service.ContextAccessService;
import com.cc01cc.p.xihe.cp.context.service.ContextService;
import com.cc01cc.p.xihe.cp.context.service.ContextSourceRefreshService;
import com.cc01cc.p.xihe.cp.context.service.EventStoreService;
import com.cc01cc.p.xihe.cp.context.service.NestedAgentsMdResolver;
import com.cc01cc.p.xihe.cp.context.service.WorkingRootContextResolver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import java.util.List;
import java.util.Map;

@RestController
    @RequestMapping("/internal/v1/context")
public class ContextController {
    private static final Logger logger = LoggerFactory.getLogger(ContextController.class);
    private final ContextService contextService;
    private final ContextSourceRefreshService sourceRefreshService;
    private final ContextAccessService accessService;
    private final ContextEventResponseMapper responseMapper;
    private final NestedAgentsMdResolver nestedAgentsMdResolver;
    private final WorkingRootContextResolver workingRoots;
    public ContextController(ContextService contextService,
                             ContextSourceRefreshService sourceRefreshService,
                             ContextAccessService accessService,
                             ContextEventResponseMapper responseMapper,
                             NestedAgentsMdResolver nestedAgentsMdResolver,
                             WorkingRootContextResolver workingRoots) {
        this.contextService = contextService;
        this.sourceRefreshService = sourceRefreshService;
        this.accessService = accessService;
        this.responseMapper = responseMapper;
        this.nestedAgentsMdResolver = nestedAgentsMdResolver;
        this.workingRoots = workingRoots;
    }
    @PreAuthorize("hasAuthority('cap:internal_service')")
    @PostMapping("/{sessionId}/events")
    public ResponseEntity<?> appendEvent(
            @PathVariable String sessionId,
            @RequestBody Map<String, Object> body) {
        if (!verifyAccess(sessionId)) {
            return forbidden();
        }
        rejectBranchOverride(body);
        String eventType = (String) body.get("type");
        Object payload = body.getOrDefault("payload", Map.of());
        var event = contextService.appendEvent(
                sessionId, resolveWorkspaceId(sessionId), resolveUserId(sessionId), eventType, payload,
                correlationIdOf(body), eventIdOf(body));
        return ResponseEntity.ok(Map.of(
                "event_id", event.getId().toString(),
                "sequence", event.getSequence(),
                "eventType", event.getEventType(),
                "created_at", event.getCreatedAt().toString()
        ));
    }
    @PreAuthorize("hasAuthority('cap:internal_service')")
    @PostMapping("/{sessionId}/events/batch")
    public ResponseEntity<?> appendBatch(
            @PathVariable String sessionId,
            @RequestBody List<Map<String, Object>> events) {
        if (!verifyAccess(sessionId)) {
            return forbidden();
        }
        List<EventStoreService.EventPayload> payloads = events.stream()
                .map(e -> {
                    rejectBranchOverride(e);
                    return new EventStoreService.EventPayload(
                            eventIdOf(e), (String) e.get("type"), e.getOrDefault("payload", Map.of()),
                            correlationIdOf(e));
                })
                .toList();
        var saved = contextService.appendBatch(
                sessionId, resolveWorkspaceId(sessionId), resolveUserId(sessionId), payloads);
        List<Long> sequences = saved.stream().map(e -> e.getSequence()).toList();
        List<String> eventIds = saved.stream().map(e -> e.getId().toString()).toList();
        return ResponseEntity.ok(Map.of("sequences", sequences, "event_ids", eventIds));
    }
    private void rejectBranchOverride(Map<String, Object> body) {
        if (body.containsKey("branch_id")) {
            throw new com.cc01cc.p.xihe.cp.config.CpApiException(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "branch_id is derived by CP and cannot be supplied by the caller");
        }
    }
    private String correlationIdOf(Map<String, Object> body) {
        Object correlationId = body.get("correlation_id");
        if (correlationId == null) {
            return null;
        }
        String value = String.valueOf(correlationId).trim();
        return value.isEmpty() || "null".equals(value) ? null : value;
    }
    private String eventIdOf(Map<String, Object> body) {
        Object eventId = body.get("event_id");
        if (eventId == null) {
            return null;
        }
        String value = String.valueOf(eventId).trim();
        return value.isEmpty() || "null".equals(value) ? null : value;
    }
    @PreAuthorize("hasAuthority('cap:internal_service')")
    @GetMapping("/{sessionId}/snapshot")
    public ResponseEntity<?> getSnapshot(
            @PathVariable String sessionId,
            @RequestParam(name = "afterSequence", defaultValue = "0") Long afterSequence,
            @RequestParam(name = "branchId", required = false) String branchId,
            @RequestParam(name = "runId", required = false) String runId) {
        if (!verifyAccess(sessionId)) {
            return forbidden();
        }
        String snapshot = contextService.getSnapshotJson(
                sessionId, resolveWorkspaceId(sessionId), resolveUserId(sessionId), afterSequence,
                branchId, runId);
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .body(snapshot);
    }
    @PreAuthorize("hasAuthority('cap:internal_service')")
    @PostMapping("/{sessionId}/refresh-sources")
    public ResponseEntity<?> refreshSources(
            @PathVariable String sessionId,
            @RequestParam(name = "runId", required = false) String runId) {
        if (!verifyAccess(sessionId)) {
            return forbidden();
        }
        String workspaceId = resolveWorkspaceId(sessionId);
        WorkingRootContextResolver.Binding binding =
                workingRoots.requireRunRoot(runId, sessionId, workspaceId, null);
        String status = sourceRefreshService.refreshForRoot(
                sessionId, workspaceId, resolveUserId(sessionId), binding.rootId(), true);
        return ResponseEntity.ok(Map.of(
                "status", status,
                "sourceKey", "AGENTS.md",
                "rootId", binding.rootId()));
    }
    @PreAuthorize("hasAuthority('cap:internal_service')")
    @PostMapping("/{sessionId}/agents-md/resolve")
    public ResponseEntity<?> resolveNestedAgentsMd(
            @PathVariable String sessionId,
            @RequestBody Map<String, Object> body) {
        if (!verifyAccess(sessionId)) {
            return forbidden();
        }
        Object rawPath = body.get("path");
        Object rawTool = body.get("tool");
        if (rawPath != null && !(rawPath instanceof String)) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "path must be a string");
        }
        String tool = rawTool instanceof String value ? value : "";
        String path = rawPath instanceof String value ? value : "";
        String runId = body.get("runId") instanceof String value ? value : "";
        String requestedRootId = body.get("rootId") instanceof String value ? value : "";
        String workspaceId = resolveWorkspaceId(sessionId);
        WorkingRootContextResolver.Binding binding =
                workingRoots.requireRunRoot(runId, sessionId, workspaceId, requestedRootId);
        NestedAgentsMdResolver.Resolution resolution = nestedAgentsMdResolver.resolve(
                sessionId, resolveUserId(sessionId), workspaceId, binding.rootId(), tool, path);
        sourceRefreshService.observeRootFacts(sessionId, workspaceId, resolveUserId(sessionId),
                binding.rootId(), binding.workingRootId());
        List<Map<String, Object>> entries = resolution.entries().stream()
                .map(entry -> Map.<String, Object>of(
                        "rootId", entry.rootId(),
                        "path", entry.path(),
                        "content", entry.content(),
                        "truncated", entry.truncated()))
                .toList();
        return ResponseEntity.ok(Map.of(
                "status", resolution.status(),
                "entries", entries,
                "diagnostics", resolution.diagnostics()));
    }
    @PreAuthorize("hasAuthority('cap:internal_service')")
    @GetMapping("/{sessionId}/events")
    public ResponseEntity<?> readEvents(
            @PathVariable String sessionId,
            @RequestParam(name = "afterSequence", defaultValue = "0") Long afterSequence) {
        if (!verifyAccess(sessionId)) {
            return forbidden();
        }
        var events = contextService.readEvents(sessionId, afterSequence);
        var response = responseMapper.events(events);
        return ResponseEntity.ok(response);
    }
    @PreAuthorize("hasAuthority('cap:internal_service')")
    @GetMapping("/{sessionId}/events/latest")
    public ResponseEntity<?> latestSequence(@PathVariable String sessionId) {
        if (!verifyAccess(sessionId)) {
            return forbidden();
        }
        Long sequence = contextService.getLatestSequence(sessionId);
        return ResponseEntity.ok(Map.of("sequence", sequence));
    }
    @PreAuthorize("hasAuthority('cap:internal_service')")
    @PostMapping("/{sessionId}/replay")
    public ResponseEntity<?> replay(
            @PathVariable String sessionId,
            @RequestBody Map<String, Object> body) {
        if (!verifyAccess(sessionId)) {
            return forbidden();
        }
        Long afterSequence = Long.valueOf(body.getOrDefault("afterSequence", "0").toString());
        var result = contextService.replay(
                sessionId, resolveWorkspaceId(sessionId), resolveUserId(sessionId), afterSequence);
        var response = responseMapper.replay(result);
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .body(response.toString());
    }
    @PreAuthorize("hasAuthority('cap:internal_service')")
    @PostMapping("/{sessionId}/compact")
    public ResponseEntity<?> compact(
            @PathVariable String sessionId,
            @RequestBody Map<String, Object> body) {
        if (!verifyAccess(sessionId)) {
            return forbidden();
        }
        Long upToSequence = body.get("upToSequence") != null
                ? Long.valueOf(body.get("upToSequence").toString())
                : null;
        Object rawBranchId = body.get("branchId");
        String branchId = rawBranchId == null ? null : String.valueOf(rawBranchId).trim();
        if (branchId != null && branchId.isEmpty()) {
            branchId = null;
        }
        var event = contextService.compact(
                sessionId, resolveWorkspaceId(sessionId), resolveUserId(sessionId), upToSequence,
                "auto", null, branchId);
        return ResponseEntity.ok(Map.of(
                "sequence", event.getSequence(),
                "eventType", event.getEventType(),
                "created_at", event.getCreatedAt().toString()
        ));
    }
    @PreAuthorize("hasAuthority('cap:internal_service')")
    @PostMapping("/{sourceSessionId}/fork")
    public ResponseEntity<?> fork(
            @PathVariable String sourceSessionId,
            @RequestBody Map<String, Object> body) {
        if (!verifyAccess(sourceSessionId)) {
            return forbidden();
        }
        Long atSequence = Long.valueOf(body.get("atSequence").toString());
        String newSessionId = (String) body.get("newAggregateId");
        Long latestSequence = contextService.fork(
                sourceSessionId, atSequence, newSessionId, resolveWorkspaceId(sourceSessionId), resolveUserId(sourceSessionId));
        return ResponseEntity.ok(Map.of("sequence", latestSequence));
    }
    private boolean verifyAccess(String sessionId) {
        return accessService.verifyAccess(sessionId);
    }
    private String resolveUserId(String sessionId) {
        return accessService.resolveUserId(sessionId);
    }
    private String resolveWorkspaceId(String sessionId) {
        return accessService.resolveWorkspaceId(sessionId);
    }
    private ResponseEntity<?> forbidden() {
        return ProblemDetailsHandler.problemResponse(HttpStatus.FORBIDDEN, "FORBIDDEN", "Access denied");
    }
}
