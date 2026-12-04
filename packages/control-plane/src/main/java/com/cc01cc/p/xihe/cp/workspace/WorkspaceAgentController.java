package com.cc01cc.p.xihe.cp.workspace;

import com.cc01cc.p.xihe.cp.agent.AgentMemoryWire;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.entity.AgentMemory;
import com.cc01cc.p.xihe.cp.service.AgentMemoryService;
import com.cc01cc.p.xihe.cp.service.AgentMemoryWriteAuthorizer;
import com.cc01cc.p.xihe.cp.service.AgentPrincipalBindingAuthority;
import com.cc01cc.p.xihe.cp.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.service.AgentSpawnSessionReadService;
import com.cc01cc.p.xihe.cp.util.JacksonNodeExit;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/workspaces/{workspaceId}/agents")
public class WorkspaceAgentController {

    /** `additionalProperties: false` on the wire is enforced here: these are the only legal keys. */
    private static final Set<String> MEMORY_CREATE_KEYS = Set.of("content", "pinned");
    private static final Set<String> MEMORY_UPDATE_KEYS = Set.of("content", "pinned");

    private final AgentPrincipalService agentPrincipalService;
    private final AgentMemoryService agentMemoryService;
    private final AgentMemoryWriteAuthorizer memoryWriteAuthorizer;
    private final AgentSpawnSessionReadService spawnSessionReadService;
    private final AgentPrincipalBindingAuthority bindingAuthority;
    private final ConfigService configService;
    private final ObjectMapper objectMapper;
    private final AuditLogger auditLogger;

    public WorkspaceAgentController(AgentPrincipalService agentPrincipalService,
                                    AgentMemoryService agentMemoryService,
                                    AgentMemoryWriteAuthorizer memoryWriteAuthorizer,
                                    AgentSpawnSessionReadService spawnSessionReadService,
                                    AgentPrincipalBindingAuthority bindingAuthority,
                                    ConfigService configService,
                                    ObjectMapper objectMapper,
                                    AuditLogger auditLogger) {
        this.agentPrincipalService = agentPrincipalService;
        this.agentMemoryService = agentMemoryService;
        this.memoryWriteAuthorizer = memoryWriteAuthorizer;
        this.spawnSessionReadService = spawnSessionReadService;
        this.bindingAuthority = bindingAuthority;
        this.configService = configService;
        this.objectMapper = objectMapper;
        this.auditLogger = auditLogger;
    }

    /**
     * task-930 (user ruling 2026-11-24): a workspace may only <b>bind</b> an existing principal,
     * never create one ("an agent created inside a workspace escapes organisation management").
     *
     * <p>{@code includeBindable=true} adds {@code bindableCandidates} to the envelope: the principals
     * the caller may pull into this workspace and that are not reachable here yet. It is an
     * <b>additive</b> opt-in — called without the flag the response is byte-identical to the frozen
     * {@code {agents:[…]}} contract, so every existing consumer (session pickers included) is
     * untouched.</p>
     *
     * <p>Reading candidates demands the {@code MANAGE_WORKSPACE_AGENTS} atom in this workspace (the
     * same gate the bind write face uses); a member without it answers 403 with no principal name in
     * the body. Plain listing stays membership-gated, exactly as before.</p>
     *
     * <p>Binding is <b>not</b> a move: it makes the principal usable in this workspace and never
     * changes its organisation membership — that stays owned by the organisation-members page
     * (the user's "created members are outside organisation management" concern is answered by
     * not creating anything here at all).</p>
     */
    @PreAuthorize("isAuthenticated()")
    @GetMapping
    public ResponseEntity<?> list(@PathVariable String workspaceId,
                                  @RequestParam(value = "includeBindable", required = false)
                                  Boolean includeBindable) {
        try {
            String actor = requireActor();
            UUID workspace = parseUuid(workspaceId);
            String defaultPrincipalId = trimToNull(configService.resolve(
                    "agent-config", "defaultAgentPrincipalId", UUID.fromString(actor), workspace));
            List<Map<String, Object>> views = agentPrincipalService.listWorkspaceAgents(
                    actor, workspace).stream()
                    .map(view -> toView(view, defaultPrincipalId)).toList();
            // PLAN-0622 M1.2 frozen envelope: `{agents:[…]}` (was a bare array before).
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("agents", views);
            // task-930: the second key exists only when the caller asked for it, so the frozen
            // single-key envelope above keeps its exact shape for every unflagged call.
            if (Boolean.TRUE.equals(includeBindable)) {
                response.put("bindableCandidates", agentPrincipalService
                        .listBindableCandidates(actor, workspace).stream()
                        .map(this::toBindableCandidateView).toList());
            }
            return ResponseEntity.ok(response);
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }

    /**
     * task-1669: the default is a config value, not a per-binding flag. The route remains the
     * workspace-agent face so the caller still passes the same two-tier authorization that the
     * panel already uses; the stored source is exactly {@code agent-config.defaultAgentPrincipalId}.
     */
    @PreAuthorize("isAuthenticated()")
    @PutMapping("/{principalId}/default")
    public ResponseEntity<?> setDefault(@PathVariable String workspaceId, @PathVariable String principalId) {
        try {
            AgentPrincipalBindingAuthority.Caller caller =
                    bindingAuthority.require(principalId, workspaceId);
            agentPrincipalService.requireActiveWorkspaceBinding(principalId, workspaceId);
            configService.putLayer("workspace", "agent-config",
                    Map.of("defaultAgentPrincipalId", principalId), caller.actorUserId(), null,
                    caller.workspaceId());
            auditLogger.record(null, "workspace-agent", "default_agent_set",
                    "principalId=" + principalId, workspaceId, caller.actorUserId());
            return ResponseEntity.noContent().build();
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }

    /** Clears the workspace layer; the config chain then falls back to user/instance. */
    @PreAuthorize("isAuthenticated()")
    @DeleteMapping("/{principalId}/default")
    public ResponseEntity<?> clearDefault(@PathVariable String workspaceId, @PathVariable String principalId) {
        try {
            AgentPrincipalBindingAuthority.Caller caller =
                    bindingAuthority.require(principalId, workspaceId);
            configService.deleteKey("workspace", "agent-config", "defaultAgentPrincipalId",
                    caller.actorUserId(), null, caller.workspaceId());
            auditLogger.record(null, "workspace-agent", "default_agent_cleared",
                    "principalId=" + principalId, workspaceId, caller.actorUserId());
            return ResponseEntity.noContent().build();
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }

    /**
     * task-448 (D-1286 / ui-2 417 P1-6): the live-cap public read face. Returns the LIVE
     * resolveCapFor evaluation (not the stored snapshot) plus its hit source and grant provenance,
     * so the UI can read the true effective cap. Additive (D-206 reversible); the gate is workspace
     * membership — the same sensitivity class as the snapshot list above, no privilege escalation.
     */
    @PreAuthorize("isAuthenticated()")
    @GetMapping("/{principalId}/effective-cap")
    public ResponseEntity<?> effectiveCap(@PathVariable String workspaceId, @PathVariable String principalId) {
        try {
            String actor = requireActor();
            AgentPrincipalService.EffectiveCapResult result =
                    agentPrincipalService.resolveCapWithSourceFor(actor, principalId, workspaceId);
            // Read-face access audit: actor/workspace/principal only — never the cap value itself.
            auditLogger.record(null, "workspace-agent", "effective_cap_read",
                    "principalId=" + principalId, workspaceId, actor);
            return ResponseEntity.ok(toEffectiveCapView(result));
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }

    /**
     * task-134 (D-1785): the workspace-level read face for "how many child sessions has this Agent
     * been delegated".
     *
     * <p>Why a new route instead of filtering the session list: {@code GET /api/v1/sessions} is the
     * CALLER's visible set (owner, or an enabled HUMAN participant), so a multi-member workspace makes
     * a client-side filter under-report silently. This face counts server-side by
     * (workspace, PRIMARY agent principal) and is therefore the only honest source for the number.</p>
     *
     * <p>Two invariants that must stay independent (Lead ruling 2026-11-17):</p>
     * <ol>
     *   <li><b>count face</b> — the whole delegated cone in this workspace, no read-visibility
     *       filter; {@code counts.all}/{@code counts.direct} are honest;</li>
     *   <li><b>content face</b> — {@code title} only for a session the caller may read
     *       (PLAN-0668 D1b keeps managers out of content read); an unreadable row answers
     *       {@code title:null, readable:false} and is still counted.</li>
     * </ol>
     *
     * <p>Gate = the member roster's gate (OWNER/EDITOR; a VIEWER answers 403 WORKSPACE_FORBIDDEN,
     * instance scope via the MANAGE_WORKSPACE_MEMBERS atom). Read-only: no durable write, no SSE.</p>
     */
    @PreAuthorize("isAuthenticated()")
    @GetMapping("/{principalId}/spawn-sessions")
    public ResponseEntity<?> spawnSessions(@PathVariable String workspaceId,
                                           @PathVariable String principalId,
                                           @RequestParam(value = "depth", required = false) String depth,
                                           @RequestParam(value = "includeArchived", required = false)
                                           Boolean includeArchived,
                                           @RequestParam(value = "limit", required = false) Integer limit) {
        try {
            AgentSpawnSessionReadService.Response result = spawnSessionReadService.read(
                    requireActor(), parseUuid(workspaceId), parseUuid(principalId),
                    depth, Boolean.TRUE.equals(includeArchived), limit);
            return ResponseEntity.ok(toSpawnSessionsView(result));
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }

    /**
     * PLAN-0629 M1-4 (C) + M1-5: the memory tab of the workspace agent dialog (read face).
     *
     * <p>Authorization reuses the list gate: a caller who cannot see the principal in this workspace
     * gets the same 404 as a principal that does not exist (no existence leak), and the read is scoped
     * to exactly this {@code (principal, workspace)} pair.</p>
     *
     * <p>Archive ruling (Lead 2026-11-03): "删除" is an <b>archive</b>. The write delete is the V99 soft
     * delete ({@code deleted_at}, no new status value), and reading it back is an explicit query:
     * {@code status=active} (default) is "what is in effect now", {@code status=retired} is the archived
     * rows, {@code status=all} is both — every row carries {@code archived}/{@code deletedAt} so the UI
     * can label 归档 rather than 删除. An unknown value is a 400, never a silent fallback. Candidates
     * are never listed in any mode.</p>
     *
     * @deprecated V107 (user ruling 2026-11-04): memory is subject-scoped, so the canonical route is
     *     {@code GET /api/v1/agent-principals/{principalId}/memories?workspaceId=…}. This nested route is
     *     kept as a forwarding alias for the in-flight UI; the workspace here authorizes the call and no
     *     longer partitions the data.
     */
    @Deprecated
    @PreAuthorize("isAuthenticated()")
    @GetMapping("/{principalId}/memories")
    public ResponseEntity<?> memories(@PathVariable String workspaceId, @PathVariable String principalId,
                                      @RequestParam(value = "status", defaultValue = "active")
                                      String status) {
        try {
            UUID workspace = parseUuid(workspaceId);
            UUID principal = parseUuid(principalId);
            boolean visible = agentPrincipalService.listWorkspaceAgents(requireActor(), workspace).stream()
                    .anyMatch(view -> view.principalId().equals(principal));
            if (!visible) {
                return ProblemDetailsHandler.problemResponse(HttpStatus.NOT_FOUND,
                        "AGENT_PRINCIPAL_NOT_FOUND", "Agent principal not found");
            }
            List<Map<String, Object>> rows = agentMemoryService
                    .listMemories(principal, AgentMemoryWire.status(status)).stream()
                    .map(AgentMemoryWire::toView).toList();
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("memories", rows);
            return ResponseEntity.ok(response);
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }

    /**
     * PLAN-0629 M1-5: the API write face of agent memory (the read face sits above).
     *
     * <p>Authorization is the {@code MEMORY_WRITE} <b>action atom</b> evaluated in this workspace by
     * {@link RequesterAuthority} — never a role name. V99 seeds it into no default role, so a normal
     * account cannot write memory until an explicit grant; {@code SUPER_ADMIN} holds every atom by
     * definition. The atom is checked <b>before</b> the visibility lookup: a caller without it learns
     * nothing about which principals exist (no existence oracle), while a caller with it still gets
     * the same 404 as the read face for a principal outside this workspace.</p>
     *
     * <p>Channel and provenance are injected here, never taken from the body: {@code origin=ui} and
     * {@code sourceRef=<userId>} are the UI channel's frozen values (D29-19), which is also what makes
     * {@code pinned} legal (only {@code ui}/{@code cli} may pin — V99 CHECK).</p>
     *
     * @deprecated V107 (user ruling 2026-11-04): canonical route is
     *     {@code POST /api/v1/agent-principals/{principalId}/memories?workspaceId=…}; this alias stays for
     *     the in-flight UI and forwards the same semantics (the row is subject-scoped).
     */
    @Deprecated
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/{principalId}/memories")
    public ResponseEntity<?> createMemory(@PathVariable String workspaceId,
                                          @PathVariable String principalId,
                                          @RequestBody(required = false) Map<String, Object> body) {
        try {
            UUID workspace = parseUuid(workspaceId);
            UUID principal = parseUuid(principalId);
            String actor = requireActor();
            requireMemoryWrite(workspace, principal);
            if (body == null || !MEMORY_CREATE_KEYS.containsAll(body.keySet())) {
                return AgentMemoryWire.invalidRequest("Body must contain only content and pinned");
            }
            if (!(body.get("content") instanceof String content)) {
                return AgentMemoryWire.invalidRequest("content is required and must be a string");
            }
            if (body.containsKey("pinned") && !(body.get("pinned") instanceof Boolean)) {
                return AgentMemoryWire.invalidRequest("pinned must be a boolean");
            }
            boolean pinned = Boolean.TRUE.equals(body.get("pinned"));
            AgentMemory saved = agentMemoryService.remember(new AgentMemoryService.MemoryWrite(
                    principal, workspace, content, AgentMemory.ORIGIN_UI, actor, pinned, actor));
            return ResponseEntity.status(HttpStatus.CREATED).body(AgentMemoryWire.envelope(saved));
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }

    /** @deprecated V107: canonical route is {@code PATCH /api/v1/agent-principals/{principalId}/memories/{memoryId}?workspaceId=…}. */
    @Deprecated
    @PreAuthorize("isAuthenticated()")
    @PatchMapping("/{principalId}/memories/{memoryId}")
    public ResponseEntity<?> updateMemory(@PathVariable String workspaceId,
                                          @PathVariable String principalId,
                                          @PathVariable String memoryId,
                                          @RequestBody(required = false) Map<String, Object> body) {
        try {
            UUID workspace = parseUuid(workspaceId);
            UUID principal = parseUuid(principalId);
            UUID memory = parseUuid(memoryId);
            String actor = requireActor();
            requireMemoryWrite(workspace, principal);
            if (body == null || body.isEmpty() || !MEMORY_UPDATE_KEYS.containsAll(body.keySet())) {
                return AgentMemoryWire.invalidRequest("Body must contain only content and/or pinned");
            }
            if (body.containsKey("content") && !(body.get("content") instanceof String)) {
                return AgentMemoryWire.invalidRequest("content must be a string");
            }
            if (body.containsKey("pinned") && !(body.get("pinned") instanceof Boolean)) {
                return AgentMemoryWire.invalidRequest("pinned must be a boolean");
            }
            String content = body.get("content") instanceof String value ? value : null;
            Boolean pinned = body.get("pinned") instanceof Boolean value ? value : null;
            AgentMemory saved = agentMemoryService.update(new AgentMemoryService.MemoryUpdate(
                    principal, workspace, memory, content, pinned, actor));
            return ResponseEntity.ok(AgentMemoryWire.envelope(saved));
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }

    /**
     * Archive one assertion ("归档", Lead ruling 2026-11-03 — <b>not</b> a hard delete).
     *
     * <p>V99 already models this as a soft delete ({@code deleted_at}), which is why no new status
     * value is invented: the row keeps its identity, its audit trail and its dedupe history, while
     * injection and the default listing stop returning it and the dedupe key is freed. Reading it back
     * is an explicit opt-in ({@code GET …?includeArchived=true}), so "归档" stays recoverable and
     * distinguishable from "never existed".</p>
     *
     * @deprecated V107: canonical route is
     *     {@code DELETE /api/v1/agent-principals/{principalId}/memories/{memoryId}?workspaceId=…}.
     */
    @Deprecated
    @PreAuthorize("isAuthenticated()")
    @DeleteMapping("/{principalId}/memories/{memoryId}")
    public ResponseEntity<?> forgetMemory(@PathVariable String workspaceId,
                                          @PathVariable String principalId,
                                          @PathVariable String memoryId) {
        try {
            UUID workspace = parseUuid(workspaceId);
            UUID principal = parseUuid(principalId);
            UUID memory = parseUuid(memoryId);
            String actor = requireActor();
            requireMemoryWrite(workspace, principal);
            agentMemoryService.forget(principal, workspace, memory, actor);
            return ResponseEntity.noContent().build();
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }

    /**
     * {@code MEMORY_WRITE} first (no existence oracle), then the workspace agent visibility gate the
     * read face already uses (404 for a principal outside this workspace).
     */
    private void requireMemoryWrite(UUID workspace, UUID principal) {
        // BL-345: same shared gate as the canonical subject route (MEMORY_WRITE first, then
        // MEMORY_WRITE_SELF + creator); this deprecated alias must not keep the old semantics.
        memoryWriteAuthorizer.require(workspace, principal);
    }

    @PreAuthorize("isAuthenticated()")
    @PutMapping("/{principalId}")
    public ResponseEntity<?> update(@PathVariable String workspaceId, @PathVariable String principalId,
                                    @RequestBody(required = false) Map<String, Object> body) {
        // D-1109 (46A): `permissions` is optional — an empty body means "inherit the role baseline".
        // The shape check stays first and stays strict: any other key, or a non-array
        // `permissions`, is 400 INVALID_REQUEST (the atoms-level 400 INVALID_PERMISSION_ATOMS is only
        // reachable from the DB-side empty-snapshot read path, not from HTTP).
        boolean hasPermissions = body != null && body.containsKey("permissions");
        if (body != null && (body.size() > 1
                || (hasPermissions && !(body.get("permissions") instanceof List<?>)))) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST,
                    "INVALID_REQUEST", "Body must be empty or contain only a permissions array");
        }
        JsonNode requestedPermissions = hasPermissions
                ? objectMapper.valueToTree(body.get("permissions"))
                : null;
        try {
            WorkspaceAgent binding = agentPrincipalService.setWorkspaceCap(
                    requireActor(), parseUuid(workspaceId), parseUuid(principalId),
                    requestedPermissions);
            return ResponseEntity.ok(Map.of(
                    "principalId", binding.getId().getPrincipalId(),
                    "workspaceId", binding.getId().getWorkspaceId(),
                    "permissions", toValue(binding.getPermissionsSnapshot()),
                    "capSource", binding.getCapSource()));
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }

    @PreAuthorize("isAuthenticated()")
    @DeleteMapping("/{principalId}")
    public ResponseEntity<?> remove(@PathVariable String workspaceId, @PathVariable String principalId) {
        try {
            boolean removed = agentPrincipalService.unbindWorkspace(
                    requireActor(), parseUuid(workspaceId), parseUuid(principalId));
            if (!removed) {
                return ProblemDetailsHandler.problemResponse(HttpStatus.NOT_FOUND,
                        "WORKSPACE_AGENT_NOT_FOUND", "Workspace Agent binding not found");
            }
            return ResponseEntity.noContent().build();
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }

    /**
     * task-134: the frozen envelope. Explicit projection (not a record dump) so a future field added
     * to the service record cannot leak onto the wire without a contract change.
     */
    private Map<String, Object> toSpawnSessionsView(AgentSpawnSessionReadService.Response result) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("workspaceId", result.workspaceId() == null ? null : result.workspaceId().toString());
        view.put("principalId", result.principalId() == null ? null : result.principalId().toString());
        view.put("depth", result.depth());
        view.put("includeArchived", result.includeArchived());
        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("all", result.counts().all());
        counts.put("direct", result.counts().direct());
        view.put("counts", counts);
        List<Map<String, Object>> rows = new java.util.ArrayList<>();
        for (AgentSpawnSessionReadService.Row row : result.sessions()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", row.id().toString());
            item.put("parentSessionId",
                    row.parentSessionId() == null ? null : row.parentSessionId().toString());
            item.put("depth", row.depth());
            item.put("direct", row.direct());
            item.put("readable", row.readable());
            item.put("title", row.title());
            item.put("archived", row.archived());
            item.put("runStatus", row.runStatus());
            item.put("active", row.active());
            item.put("spawnedAt", row.spawnedAt() == null ? null : row.spawnedAt().toString());
            rows.add(item);
        }
        view.put("sessions", rows);
        view.put("truncated", result.truncated());
        view.put("limit", result.limit());
        return view;
    }

    /** task-448: serialize the live-cap read face. effectiveCap is a Jackson-2 node => JacksonNodeExit. */
    private Map<String, Object> toEffectiveCapView(AgentPrincipalService.EffectiveCapResult result) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("principalId", result.principalId().toString());
        view.put("workspaceId", result.workspaceId().toString());
        view.put("effectiveCap", JacksonNodeExit.toDocument(objectMapper, result.effectiveCap()));
        // Hit source at the capability-atom layer: which layer granted the binding atoms.
        Map<String, Object> capSource = new LinkedHashMap<>();
        capSource.put("binding", result.bindingSource());
        view.put("capSource", capSource);
        // P1-1 provenance: the grant-row ids behind the evaluation (audit already holds the full chain).
        Map<String, Object> provenance = new LinkedHashMap<>();
        provenance.put("principalGrantIds", result.principalGrantIds().stream().map(UUID::toString).toList());
        provenance.put("bindingGrantIds", result.bindingGrantIds().stream().map(UUID::toString).toList());
        // task-87: grant id → source label for the SAME ids (union of both lists). Always emitted,
        // empty object when neither list has a row — a caller must be able to iterate it without a
        // null check, and an absent key would read as "this face has no labels" instead of "none yet".
        provenance.put("grantSources", new LinkedHashMap<>(result.grantSources()));
        view.put("provenance", provenance);
        // P1-2 defaultGrants: the read-face authorization default grant set (workspace members; the
        // gate is membership, evaluated at the atom layer — no role-name special-case).
        // task-481: the value is the membership marker token, NOT a role-name list. Emitting
        // [OWNER,EDITOR,VIEWER] here contradicted both this comment and the OpenAPI description,
        // and nothing consumed it, so the wrong value stayed invisible until a field-level check.
        view.put("defaultGrants", Map.of("readFace", List.of("workspace-member")));
        view.put("bound", result.bound());
        return view;
    }

    private Map<String, Object> toView(AgentPrincipalService.WorkspaceAgentView view,
                                       String defaultPrincipalId) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("principalId", view.principalId());
        result.put("name", view.name());
        result.put("templateId", view.templateId());
        result.put("templateName", view.templateName());
        result.put("createdAt", view.createdAt().toString());
        result.put("origin", view.origin());
        // PLAN-0622 M1.2: `permissions` -> `permissionsSnapshot`, plus the mandatory `source`.
        result.put("permissionsSnapshot", toValue(view.permissions()));
        // D-1109: null = no cap binding row (bound=false); the UI reads "baseline" as the
        // inherited state instead of pretending the stored atoms were pinned by a caller.
        result.put("capSource", view.capSource());
        // D26: whether this row is bound to the workspace (visible-without-binding rows are false).
        result.put("bound", view.bound());
        // task-83 Gap D: hook subscriptions — the subscription row must light up on the wire.
        // PLAN-0625 Gap I: hooks are an *object* document ({advisors:[…]}), not the permissions
        // array — the array projection below silently answered `[]` for every row, so the UI could
        // never render the subscription.
        result.put("hooks", JacksonNodeExit.toDocument(objectMapper, view.hooks()));
        // PLAN-0629 M1 (Lead ruling 2026-11-02): the workspace agent list carries the subject's memory
        // policy too, or the UI cannot show/manage it.
        result.put("contextPolicy", JacksonNodeExit.toDocument(objectMapper, view.contextPolicy()));
        // D27: `disabledAt` is projected as a boolean — the UI gates badges/buttons on it.
        result.put("disabled", view.disabled());
        // task-1669: one server-side default read face. The value is the resolved config chain,
        // not a local guess and not a resurrected workspace_agents flag.
        result.put("isDefault", view.principalId().toString().equals(defaultPrincipalId));
        // task-1854: the first-run wizard verifies the seeded Lead's model through this list;
        // omitting the pair made a bound principal read as "unbound". Nulls stay null so the
        // wizard still fails closed when no model intent exists.
        result.put("defaultModelProvider", view.defaultModelProvider());
        result.put("defaultModelName", view.defaultModelName());
        // BL-326 / BL-320 L2 (2026-11-05): `presetIds` is `required` in the published WorkspaceAgentView
        // and the service record computes it (PLAN-0629: "the workspace-scoped presets that authorize
        // this row"), but this hand-written serializer never emitted it — `git log -S'roleIds'` on this
        // file shows no commit, i.e. the field was silently dropped since it was introduced. The UI's
        // AgentRoleBindingsSection is designed against it.
        result.put("presetIds", view.roleIds());
        return result;
    }

    private static String trimToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    /**
     * task-930: explicit projection of a bindable candidate (same reason as {@link #toView} — a field
     * added to the service record must never leak onto the wire without a contract change).
     */
    private Map<String, Object> toBindableCandidateView(AgentPrincipalService.BindableCandidate candidate) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("principalId", candidate.principalId());
        result.put("name", candidate.name());
        result.put("origin", candidate.origin());
        result.put("disabled", candidate.disabled());
        result.put("bindable", candidate.bindable());
        // null when bindable — the field is always present so a caller can switch on it.
        result.put("unbindableReason", candidate.unbindableReason());
        return result;
    }

    // PLAN-0625 Gap I/J / PLAN-0633 C1: Jackson-2 nodes leave through JacksonNodeExit only — the rule
    // and its rationale live there (single source), and two mechanical gates enforce it.

    private static List<Map<String, String>> toValue(JsonNode permissions) {
        List<Map<String, String>> result = new java.util.ArrayList<>();
        if (permissions != null && permissions.isArray()) {
            for (JsonNode permission : permissions) {
                Map<String, String> atom = new LinkedHashMap<>();
                atom.put("actionClass", permission.path("actionClass").asText());
                if (permission.has("resource")) {
                    atom.put("resource", permission.path("resource").asText());
                }
                result.add(atom);
            }
        }
        return result;
    }

    private String requireActor() {
        String actor = TenantContext.getUserId();
        if (actor == null || actor.isBlank()) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED", "Authentication required");
        }
        return actor;
    }

    private UUID parseUuid(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "A valid UUID is required", e);
        }
    }
}
