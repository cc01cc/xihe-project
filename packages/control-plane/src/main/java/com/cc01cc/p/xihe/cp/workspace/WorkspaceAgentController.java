package com.cc01cc.p.xihe.cp.workspace;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalBindingAuthority;
import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.principal.service.AgentSpawnSessionReadService;
import com.cc01cc.p.xihe.cp.util.JacksonNodeExit;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/workspaces/{workspaceId}/agents")
public class WorkspaceAgentController {

    private final AgentPrincipalService agentPrincipalService;
    private final AgentSpawnSessionReadService spawnSessionReadService;
    private final AgentPrincipalBindingAuthority bindingAuthority;
    private final ConfigService configService;
    private final ObjectMapper objectMapper;
    private final AuditLogger auditLogger;

    public WorkspaceAgentController(AgentPrincipalService agentPrincipalService,
                                    AgentSpawnSessionReadService spawnSessionReadService,
                                    AgentPrincipalBindingAuthority bindingAuthority,
                                    ConfigService configService,
                                    ObjectMapper objectMapper,
                                    AuditLogger auditLogger) {
        this.agentPrincipalService = agentPrincipalService;
        this.spawnSessionReadService = spawnSessionReadService;
        this.bindingAuthority = bindingAuthority;
        this.configService = configService;
        this.objectMapper = objectMapper;
        this.auditLogger = auditLogger;
    }

    /**
     * A workspace may only <b>bind</b> an existing principal,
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
     * the body. Plain listing stays membership-gated.</p>
     *
     * <p>Binding is <b>not</b> a move: it makes the principal usable in this workspace and never
     * changes its organisation membership — that stays owned by the organisation-members page
     * (the "created members are outside organisation management" concern is answered by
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
            // Frozen envelope: `{agents:[…]}`.
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("agents", views);
            // The second key exists only when the caller asked for it, so the frozen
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
     * The default is a config value, not a per-binding flag. The route remains the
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
     * The live-cap public read face. Returns the LIVE
     * resolveCapFor evaluation (not the stored snapshot) plus its hit source and grant provenance,
     * so the UI can read the true effective cap. Additive; the gate is workspace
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
     * The workspace-level read face for "how many child sessions has this Agent
     * been delegated".
     *
     * <p>Why a new route instead of filtering the session list: {@code GET /api/v1/sessions} is the
     * CALLER's visible set (owner, or an enabled HUMAN participant), so a multi-member workspace makes
     * a client-side filter under-report silently. This face counts server-side by
     * (workspace, default-TO agent principal) and is therefore the only honest source for the number.</p>
     *
     * <p>Two invariants that must stay independent:</p>
     * <ol>
     *   <li><b>count face</b> — the whole delegated cone in this workspace, no read-visibility
     *       filter; {@code counts.all}/{@code counts.direct} are honest;</li>
     *   <li><b>content face</b> — {@code title} only for a session the caller may read
     *       (managers are kept out of content read); an unreadable row answers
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

    @PreAuthorize("isAuthenticated()")
    @PutMapping("/{principalId}")
    public ResponseEntity<?> update(@PathVariable String workspaceId, @PathVariable String principalId,
                                    @RequestBody(required = false) Map<String, Object> body) {
        // `permissions` is optional — an empty body means "inherit the role baseline".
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
     * The frozen envelope. Explicit projection (not a record dump) so a future field added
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

    /** Serialize the live-cap read face. effectiveCap is a Jackson node => JacksonNodeExit. */
    private Map<String, Object> toEffectiveCapView(AgentPrincipalService.EffectiveCapResult result) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("principalId", result.principalId().toString());
        view.put("workspaceId", result.workspaceId().toString());
        view.put("effectiveCap", JacksonNodeExit.toDocument(objectMapper, result.effectiveCap()));
        // Hit source at the capability-atom layer: which layer granted the binding atoms.
        Map<String, Object> capSource = new LinkedHashMap<>();
        capSource.put("binding", result.bindingSource());
        view.put("capSource", capSource);
        // Provenance: the grant-row ids behind the evaluation (audit already holds the full chain).
        Map<String, Object> provenance = new LinkedHashMap<>();
        provenance.put("principalGrantIds", result.principalGrantIds().stream().map(UUID::toString).toList());
        provenance.put("bindingGrantIds", result.bindingGrantIds().stream().map(UUID::toString).toList());
        // Grant id → source label for the SAME ids (union of both lists). Always emitted,
        // empty object when neither list has a row — a caller must be able to iterate it without a
        // null check, and an absent key would read as "this face has no labels" instead of "none yet".
        provenance.put("grantSources", new LinkedHashMap<>(result.grantSources()));
        view.put("provenance", provenance);
        // defaultGrants: the read-face authorization default grant set (workspace members; the
        // gate is membership, evaluated at the atom layer — no role-name special-case).
        // The value is the membership marker token, NOT a role-name list: [OWNER,EDITOR,VIEWER] here
        // would contradict both this rule and the OpenAPI description.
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
        // `permissions` -> `permissionsSnapshot`, plus the mandatory `source`.
        result.put("permissionsSnapshot", toValue(view.permissions()));
        // null = no cap binding row (bound=false); the UI reads "baseline" as the
        // inherited state instead of pretending the stored atoms were pinned by a caller.
        result.put("capSource", view.capSource());
        // Whether this row is bound to the workspace (visible-without-binding rows are false).
        result.put("bound", view.bound());
        // Hook subscriptions — the subscription row must light up on the wire.
        // Hooks are an *object* document ({advisors:[…]}), not the permissions
        // array: an array projection would answer `[]` for every row, so the UI could
        // never render the subscription.
        result.put("hooks", JacksonNodeExit.toDocument(objectMapper, view.hooks()));
        // The workspace agent list carries the subject's memory
        // policy too, or the UI cannot show/manage it.
        result.put("contextPolicy", JacksonNodeExit.toDocument(objectMapper, view.contextPolicy()));
        // `disabledAt` is projected as a boolean — the UI gates badges/buttons on it.
        result.put("disabled", view.disabled());
        // One server-side default read face. The value is the resolved config chain,
        // not a local guess and not a resurrected workspace_agents flag.
        result.put("isDefault", view.principalId().toString().equals(defaultPrincipalId));
        // The first-run wizard verifies the seeded Lead's model through this list;
        // omitting the pair made a bound principal read as "unbound". Nulls stay null so the
        // wizard still fails closed when no model intent exists.
        result.put("defaultModelProvider", view.defaultModelProvider());
        result.put("defaultModelName", view.defaultModelName());
        // `presetIds` is `required` in the published WorkspaceAgentView and the service record
        // computes it ("the workspace-scoped presets that authorize this row"), so the serializer
        // must emit it: the UI's AgentRoleBindingsSection is designed against it.
        result.put("presetIds", view.roleIds());
        return result;
    }

    private static String trimToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    /**
     * Explicit projection of a bindable candidate (same reason as {@link #toView} — a field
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

    // Jackson nodes leave through JacksonNodeExit only — the rule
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
