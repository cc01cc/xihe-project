package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.context.service.ContextService;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.context.service.ContextTemplateService;
import com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService;
import com.cc01cc.p.xihe.cp.chat.service.SessionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/sessions")
public class SessionController {
    private static final Logger logger = LoggerFactory.getLogger(SessionController.class);
    private static final Duration SESSION_DELETE_SSE_WAIT = Duration.ofSeconds(2);
    private final SessionService sessionService;
    private final SessionForkService sessionForkService;
    private final com.cc01cc.p.xihe.cp.chat.service.SessionDerivedStateService derivedStateService;
    private final ContextService contextService;
    private final ChatActiveRunRegistry activeRunRegistry;
    private final ChatRunCancellationService chatRunCancellationService;
    private final SseEmitterManager sseEmitterManager;
    private final com.cc01cc.p.xihe.cp.operation.JobScopeClosureService jobScopeClosureService;
    private final SessionCreationService sessionCreationService;
    private final SessionParticipantService sessionParticipantService;
    public SessionController(SessionService sessionService,
                             SessionForkService sessionForkService,
                             com.cc01cc.p.xihe.cp.chat.service.SessionDerivedStateService derivedStateService,
                             ContextService contextService,
                             ChatActiveRunRegistry activeRunRegistry,
                             ChatRunCancellationService chatRunCancellationService,
                             SseEmitterManager sseEmitterManager,
                             com.cc01cc.p.xihe.cp.operation.JobScopeClosureService jobScopeClosureService,
                             SessionCreationService sessionCreationService,
                             SessionParticipantService sessionParticipantService) {
        this.sessionService = sessionService;
        this.sessionForkService = sessionForkService;
        this.derivedStateService = derivedStateService;
        this.contextService = contextService;
        this.activeRunRegistry = activeRunRegistry;
        this.chatRunCancellationService = chatRunCancellationService;
        this.sseEmitterManager = sseEmitterManager;
        this.jobScopeClosureService = jobScopeClosureService;
        this.sessionCreationService = sessionCreationService;
        this.sessionParticipantService = sessionParticipantService;
    }
    private Map<String, Object> view(Session session) {
        UUID primaryPrincipalId = sessionParticipantService.defaultToPrincipalIdFor(session.getId()).orElse(null);
        var effective = sessionService.effectiveWorkingRoot(session).orElse(null);
        return SessionViews.toView(session, primaryPrincipalId,
                effective == null ? null : effective.rootId(),
                effective == null ? null : effective.source());
    }
    @GetMapping
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<?> list(
            @RequestParam(value = "scope", required = false) String scope) {
        String userId = TenantContext.getUserId();
        String workspaceId = TenantContext.getWorkspaceId();
        if (scope != null && !SessionService.SCOPE_WORKSPACELESS.equals(scope)) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST, "INVALID_SCOPE",
                    "Unknown session list scope: " + scope);
        }
        boolean workspaceless = SessionService.SCOPE_WORKSPACELESS.equals(scope);
        if (userId == null || (!workspaceless && workspaceId == null)) {
            return ProblemDetailsHandler.workspaceContextRequired();
        }
        List<Session> readable = sessionService.listReadable(userId, workspaceId, scope);
        Map<UUID, UUID> primaries = sessionParticipantService.defaultToPrincipalIdsFor(
                readable.stream().map(Session::getId).toList());
        List<Map<String, Object>> sessions = readable.stream()
                .map(session -> toSummary(session, primaries.get(session.getId())))
                .toList();
        return ResponseEntity.ok(Map.of("sessions", sessions));
    }
    @PostMapping("/{sessionId}/fork")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<?> fork(@PathVariable String sessionId,
                                  @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
                                  @RequestBody(required = false) ForkRequest request) {
        String userId = TenantContext.getUserId();
        String workspaceId = TenantContext.getWorkspaceId();
        if (request == null
                || request.sourceBranchId() == null || request.sourceBranchId().isBlank()
                || request.anchorMessageId() == null || request.anchorMessageId().isBlank()) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "sourceBranchId and anchorMessageId are required");
        }
        try {
            SessionForkService.ForkResult result = sessionForkService.fork(
                    sessionId, userId, workspaceId,
                    request.sourceBranchId(), request.anchorMessageId(), idempotencyKey);
            String childId = result.session().getId().toString();
            HttpStatus success = result.replayed() ? HttpStatus.OK : HttpStatus.CREATED;
            return ResponseEntity.status(success)
                    .location(URI.create("/api/v1/sessions/" + childId))
                    .body(toForkView(result.session()));
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }
    @PostMapping("/{sessionId}/compact")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<?> compact(@PathVariable String sessionId,
                                     @RequestBody(required = false) Map<String, Object> body) {
        Session session = sessionService.requireCurrent(sessionId, TenantContext.getUserId(), TenantContext.getWorkspaceId());
        Object rawBranchId = body == null ? null : body.get("branchId");
        if (!(rawBranchId instanceof String branchValue) || branchValue.isBlank()) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "branchId is required");
        }
        String branchId;
        try {
            branchId = UUID.fromString(branchValue).toString();
        } catch (IllegalArgumentException invalidBranchId) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "branchId must be a UUID");
        }
        if (activeRunRegistry.hasActive(sessionId)) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.CONFLICT, "BRANCH_LOCK",
                    "A chat run is already active for this session; compaction is deferred until it finishes");
        }
        Long upToSequence = null;
        if (body != null && body.get("upToSequence") != null) {
            try {
                upToSequence = Long.valueOf(body.get("upToSequence").toString());
                if (upToSequence < 0) {
                    throw new NumberFormatException("negative cursor");
                }
            } catch (NumberFormatException invalidCursor) {
                return ProblemDetailsHandler.problemResponse(
                        HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "upToSequence must be a non-negative integer");
            }
        }
        var event = contextService.compact(
                sessionId, session.getWorkspaceId(), session.getUserId(), upToSequence,
                "manual", null, branchId);
        return ResponseEntity.ok(Map.of(
                "sequence", event.getSequence(),
                "eventType", event.getEventType(),
                "createdAt", event.getCreatedAt().toString()
        ));
    }
    @GetMapping("/{sessionId}")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<?> get(@PathVariable String sessionId) {
        String userId = TenantContext.getUserId();
        String workspaceId = TenantContext.getWorkspaceId();
        try {
            return ResponseEntity.ok(view(sessionService.requireReadable(sessionId, userId, workspaceId)));
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }
    @GetMapping("/{sessionId}/derived-state")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<?> derivedState(@PathVariable String sessionId) {
        try {
            UUID.fromString(sessionId);
        } catch (IllegalArgumentException invalidSessionId) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.NOT_FOUND, "SESSION_NOT_FOUND", "Session not found");
        }
        try {
            Session parent = sessionService.requireReadable(
                    sessionId, TenantContext.getUserId(), TenantContext.getWorkspaceId());
            return ResponseEntity.ok(derivedStateService.project(parent));
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }
    @PostMapping
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<?> create(
            @RequestBody(required = false) SessionRequests.CreateSessionRequest request,
            @RequestHeader(value = "X-Workspace-Id", required = false) String workspaceHeader) {
        try {
            Session session = sessionCreationService.create(TenantContext.getUserId(), null, workspaceHeader,
                    request == null ? null : request.workspaceId(),
                    SessionRequests.paramsFrom(request));
            return ResponseEntity.status(HttpStatus.CREATED).body(view(session));
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }
    @PatchMapping("/{sessionId}")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<?> update(
            @PathVariable String sessionId,
            @RequestBody(required = false) UpdateSessionRequest request) {
        String userId = TenantContext.getUserId();
        String workspaceId = TenantContext.getWorkspaceId();
        try {
            String title = request == null ? null : request.title();
            String modelProvider = request == null ? null : request.modelProvider();
            String modelName = request == null ? null : request.modelName();
            String providerConnectionId = request == null ? null : request.providerConnectionId();
            ContextTemplateService.TemplateSelection selection = request == null ? null : selection(
                    request.contextTemplateLayer(), request.contextTemplateId(), request.contextTemplateVersion());
            Session session = sessionService.updateBinding(sessionId, userId, workspaceId,
                    title, modelProvider, modelName, providerConnectionId,
                    request == null ? null : request.connectionRevision(), selection,
                    request != null && Boolean.TRUE.equals(request.confirmedTypeChange()),
                    request != null && Boolean.TRUE.equals(request.clearModelBinding()),
                    request == null ? null : request.workingRootId(),
                    request != null && Boolean.TRUE.equals(request.clearWorkingRoot()));
            return ResponseEntity.ok(view(session));
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }
    @PatchMapping("/{sessionId}/api-request-template")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<?> updateContextTemplate(@PathVariable String sessionId,
                                                   @RequestBody ContextTemplateBindingRequest request) {
        try {
            if (request == null || request.layer() == null || request.templateId() == null
                    || request.version() == null) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "layer, templateId and version are required");
            }
            Session session = sessionService.updateApiTemplate(sessionId, TenantContext.getUserId(),
                    TenantContext.getWorkspaceId(), request.layer(), request.templateId(), request.version(), request.connectionRevision());
            return ResponseEntity.ok(view(session));
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }
    @PostMapping("/{sessionId}/bind-defaults")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<?> bindDefaults(@PathVariable String sessionId) {
        try {
            Session session = sessionService.rebindDefaultBinding(sessionId,
                    TenantContext.getUserId(), TenantContext.getWorkspaceId());
            return ResponseEntity.ok(view(session));
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }
    @DeleteMapping("/{sessionId}")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<?> delete(@PathVariable String sessionId) {
        String userId = TenantContext.getUserId();
        String workspaceId = TenantContext.getWorkspaceId();
        try {
            sessionService.beginDeleteIntent(sessionId, userId, workspaceId);
            List<String> inFlightRuns = chatRunCancellationService.cancelInFlightForSession(
                    sessionId, userId, workspaceId, "session_deleted");
            chatRunCancellationService.awaitTerminalDelivery(
                    sessionId, inFlightRuns, SESSION_DELETE_SSE_WAIT);
            try {
                jobScopeClosureService.closeSessionScope(sessionId);
            } catch (RuntimeException e) {
                logger.warn("[LIFECYCLE] service=cp event=job_scope_session_close_failed sessionId={} error={}",
                        sessionId, e.getMessage());
            }
            sessionService.delete(sessionId, userId, workspaceId);
            sseEmitterManager.complete(sessionId);
            logger.info("[LIFECYCLE] service=cp event=session_deleted sessionId={} inFlightRuns={} outcome=ok",
                    sessionId, inFlightRuns.size());
            return ResponseEntity.noContent().build();
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        } catch (RuntimeException e) {
            logger.error("[LIFECYCLE] service=cp event=session_delete_failed sessionId={} error={}",
                    sessionId, e.getMessage(), e);
            throw e;
        }
    }
    private Map<String, Object> toForkView(Session session) {
        Map<String, Object> forked = view(session);
        forked.put("kind", session.getKind());
        forked.put("spawnedFromSessionId", session.getSpawnedFromSessionId());
        forked.put("spawnedFromRunId", session.getSpawnedFromRunId());
        forked.put("spawnedAt", session.getSpawnedAt() == null ? null : session.getSpawnedAt().toString());
        return forked;
    }
    private static Map<String, Object> toSummary(Session session, UUID agentPrincipalId) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", session.getId());
        view.put("title", session.getTitle());
        view.put("kind", session.getKind());
        view.put("spawnedFromSessionId", session.getSpawnedFromSessionId());
        view.put("spawnedAt", session.getSpawnedAt() == null ? null : session.getSpawnedAt().toString());
        view.put("workspaceId", session.getWorkspaceId());
        view.put("ownerUserId", session.getUserId());
        view.put("workingRootId", session.getWorkingRootId());
        view.put("agentPrincipalId", agentPrincipalId == null ? null : agentPrincipalId.toString());
        view.put("contextTemplateLayer", session.getContextTemplateLayer());
        view.put("contextTemplateId", session.getContextTemplateId());
        view.put("contextTemplateVersion", session.getContextTemplateVersion());
        view.put("isolation", session.getIsolationMode() == null
                ? Session.ISOLATION_WORKSPACE : session.getIsolationMode());
        view.put("providerConnectionId", session.getProviderConnectionId());
        view.put("modelProvider", session.getModelProvider());
        view.put("modelName", session.getModelName());
        return view;
    }
    public record ContextTemplateBindingRequest(String layer, String templateId, Integer version, Long connectionRevision) {
        public ContextTemplateBindingRequest(String layer, String templateId, Integer version) {
            this(layer, templateId, version, null);
        }
    }
    public record ForkRequest(String sourceBranchId, String anchorMessageId) {}
    public record UpdateSessionRequest(String title, String modelProvider, String modelName,
                                       String providerConnectionId, Long connectionRevision,
                                       String contextTemplateLayer, String contextTemplateId, Integer contextTemplateVersion,
                                       Boolean confirmedTypeChange, Boolean clearModelBinding,
                                       String workingRootId, Boolean clearWorkingRoot) {
        public UpdateSessionRequest(String title, String modelProvider, String modelName, String providerConnectionId) {
            this(title, modelProvider, modelName, providerConnectionId, null, null, null, null,
                    null, false, null, false);
        }
    }
    private static ContextTemplateService.TemplateSelection selection(String layer, String id, Integer version) {
        if (layer == null && id == null && version == null) {
            return null;
        }
        if (layer == null || id == null || version == null) {
            throw com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService.invalid("A complete template triple is required");
        }
        return new ContextTemplateService.TemplateSelection(layer, id, version);
    }
}
