package com.cc01cc.p.xihe.cp.agent;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.entity.AgentMemory;
import com.cc01cc.p.xihe.cp.service.AgentMemoryService;
import com.cc01cc.p.xihe.cp.service.AgentMemoryWriteAuthorizer;
import com.cc01cc.p.xihe.cp.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.service.MemoryExportService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The <b>subject-level</b> agent memory API (user ruling 2026-11-04, V107): memory follows the agent
 * principal, not the workspace, so the canonical paths hang off {@code /agent-principals/{principalId}}
 * and the workspace travels as a <b>query parameter</b> that only authorizes the call.
 *
 * <p>Why the workspace is still required ({@code ?workspaceId=}): the authority atom
 * ({@code MEMORY_WRITE}) is evaluated <b>in a workspace</b> by {@link RequesterAuthority} — that is the
 * existing, tested authorization surface, and moving it would touch the role-binding lane. So the
 * parameter means "evaluate my grants in this workspace", never "which memory set" — the same agent in
 * two workspaces reads the very same rows, which is the whole point of the ruling.</p>
 *
 * <p>Consequences enforced here:</p>
 * <ul>
 *   <li>{@code MEMORY_WRITE} is checked <b>before</b> the visibility lookup: a caller without it learns
 *       nothing about which principals exist (no existence oracle), and a caller with it still gets the
 *       same 404 as before for a principal that is not bound to the authorizing workspace.</li>
 *   <li>Channel and provenance are injected, never taken from the body: {@code origin=ui} and
 *       {@code sourceRef=<actor>} are the UI channel's frozen values (D29-19), which is also what makes
 *       {@code pinned} legal (only {@code ui}/{@code cli} may pin).</li>
 *   <li>The response view has no workspace field ({@link AgentMemoryWire}): a row is not "owned" by the
 *       workspace that authorized the request.</li>
 * </ul>
 *
 * <p>The old workspace-nested routes stay alive as deprecated forwarders
 * ({@link WorkspaceAgentController}) so an older UI cannot break mid-migration.</p>
 */
@RestController
@RequestMapping("/api/v1/agent-principals/{principalId}/memories")
public class AgentPrincipalMemoryController {

    /** `additionalProperties: false` on the wire is enforced here: these are the only legal keys. */
    private static final Set<String> MEMORY_UPDATE_KEYS = Set.of("content", "pinned");

    private final AgentPrincipalService agentPrincipalService;
    private final AgentMemoryService agentMemoryService;
    private final AgentMemoryWriteAuthorizer memoryWriteAuthorizer;
    private final MemoryExportService memoryExportService;
    private final OwnerContentDisclosure ownerContentDisclosure;

    public AgentPrincipalMemoryController(AgentPrincipalService agentPrincipalService,
                                          AgentMemoryService agentMemoryService,
                                          AgentMemoryWriteAuthorizer memoryWriteAuthorizer,
                                          MemoryExportService memoryExportService,
                                          OwnerContentDisclosure ownerContentDisclosure) {
        this.agentPrincipalService = agentPrincipalService;
        this.agentMemoryService = agentMemoryService;
        this.memoryWriteAuthorizer = memoryWriteAuthorizer;
        this.memoryExportService = memoryExportService;
        this.ownerContentDisclosure = ownerContentDisclosure;
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping
    public ResponseEntity<?> list(@PathVariable("principalId") String principalId,
                                  @RequestParam("workspaceId") String workspaceId,
                                  @RequestParam(value = "status", defaultValue = "active") String status) {
        try {
            UUID workspace = parseUuid(workspaceId);
            UUID principal = parseUuid(principalId);
            requireVisible(workspace, principal);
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

    @PreAuthorize("isAuthenticated()")
    @PostMapping
    public ResponseEntity<?> create(@PathVariable("principalId") String principalId,
                                    @RequestParam("workspaceId") String workspaceId,
                                    @RequestBody(required = false) Map<String, Object> body) {
        try {
            UUID workspace = parseUuid(workspaceId);
            UUID principal = parseUuid(principalId);
            String actor = requireActor();
            requireMemoryWrite(workspace, principal);
            AgentMemoryWire.CreateBody parsed = AgentMemoryWire.parseCreate(body);
            AgentMemory saved = agentMemoryService.remember(new AgentMemoryService.MemoryWrite(
                    AgentMemoryService.MemoryOwner.agent(principal), workspace, parsed.content(),
                    AgentMemory.ORIGIN_UI, actor, parsed.pinned(), actor, List.of(),
                    parsed.slotKey(), parsed.conflict()));
            return ResponseEntity.status(HttpStatus.CREATED).body(AgentMemoryWire.envelope(saved));
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }

    @PreAuthorize("isAuthenticated()")
    @PatchMapping("/{memoryId}")
    public ResponseEntity<?> update(@PathVariable("principalId") String principalId,
                                    @PathVariable("memoryId") String memoryId,
                                    @RequestParam("workspaceId") String workspaceId,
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
     * task-2001: the single-memory body read. The path names the Agent whose partition authored
     * the row; the data subject is loaded from the persisted row, never from the request. The
     * body is returned only after {@link OwnerContentDisclosure} evaluates the four-tier policy.
     */
    @PreAuthorize("isAuthenticated()")
    @GetMapping("/{memoryId}")
    public ResponseEntity<?> read(@PathVariable("principalId") String principalId,
                                  @PathVariable("memoryId") String memoryId,
                                  @RequestParam(value = "reason", required = false) String reason) {
        try {
            UUID principal = parseUuid(principalId);
            UUID memory = parseUuid(memoryId);
            AgentMemory row = agentMemoryService.findOwnerReadableMemory(principal, memory)
                    .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                            "MEMORY_NOT_FOUND", "Memory entry not found"));
            OwnerContentDisclosure.ResourceFact fact = new OwnerContentDisclosure.ResourceFact(
                    row.getSubjectUserId(), principal, "memory", memoryId, reason);
            OwnerContentDisclosure.ReadResult<AgentMemory> disclosure =
                    ownerContentDisclosure.readOrMask(fact, currentUserId(), () -> row);
            return ResponseEntity.ok(Map.of("memory",
                    AgentMemoryWire.toDisclosureView(row, disclosure.decision())));
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }

    /**
     * Archive one assertion ("归档", Lead ruling 2026-11-03 — <b>not</b> a hard delete).
     *
     * <p>V99 already models this as a soft delete ({@code deleted_at}), which is why no new status value
     * is invented: the row keeps its identity, its audit trail and its dedupe history, while injection
     * and the default listing stop returning it and the dedupe key is freed. Reading it back is an
     * explicit opt-in ({@code GET …?status=retired|all}), so "归档" stays recoverable and
     * distinguishable from "never existed".</p>
     */
    @PreAuthorize("isAuthenticated()")
    @DeleteMapping("/{memoryId}")
    public ResponseEntity<?> forget(@PathVariable("principalId") String principalId,
                                    @PathVariable("memoryId") String memoryId,
                                    @RequestParam("workspaceId") String workspaceId) {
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
     * task-2008 draft: export the authenticated user's own memories ({@code user} + {@code agent_user}).
     *
     * <p>The path carries a principal id only because this controller is the existing memory face.
     * That id is <b>not</b> the target: export is user-scoped, so a caller cannot ask for someone
     * else's data by naming their principal. The endpoint stays a draft until task-2009 freezes the
     * wire and generated client.</p>
     *
     * <p>No request body is accepted. A body that tries to name {@code userId}/{@code subjectUserId}
     * is rejected rather than silently ignored, which makes the "target only from the authenticated
     * subject" rule observable.</p>
     */
    @PreAuthorize("isAuthenticated()")
    @GetMapping("/export")
    public ResponseEntity<?> exportOwn(@PathVariable("principalId") String principalId,
                                       @RequestBody(required = false) Map<String, Object> body) {
        try {
            parseUuid(principalId);
            if (body != null && !body.isEmpty()) {
                return AgentMemoryWire.invalidRequest(
                        "Export takes no body; the target user comes from the authenticated subject");
            }
            return ResponseEntity.ok(memoryExportService.export(currentUserId()));
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }

    /**
     * task-2008 draft: delete one memory owned by the authenticated user.
     *
     * <p>Unlike the archive endpoint above, this route is <b>user</b>-owned: it is reachable for a
     * {@code user}/{@code agent_user} row only, not for an Agent-private row. The principal path
     * segment is still shape-checked for a stable 400, but it cannot select the target.</p>
     */
    @PreAuthorize("isAuthenticated()")
    @DeleteMapping("/own/{memoryId}")
    public ResponseEntity<?> deleteOwn(@PathVariable("principalId") String principalId,
                                       @PathVariable("memoryId") String memoryId) {
        try {
            parseUuid(principalId);
            memoryExportService.delete(currentUserId(), parseUuid(memoryId));
            return ResponseEntity.noContent().build();
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }

    /**
     * {@code MEMORY_WRITE} first (no existence oracle), then the workspace visibility gate the read
     * face has always used (404 for a principal outside the authorizing workspace).
     */
    private void requireMemoryWrite(UUID workspace, UUID principal) {
        // BL-345: MEMORY_WRITE (any subject) first, then MEMORY_WRITE_SELF + creator; both in the
        // shared authorizer so this route and the deprecated forwarder cannot drift apart.
        memoryWriteAuthorizer.require(workspace, principal);
    }

    private void requireVisible(UUID workspace, UUID principal) {
        boolean visible = agentPrincipalService.listWorkspaceAgents(requireActor(), workspace).stream()
                .anyMatch(view -> view.principalId().equals(principal));
        if (!visible) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "AGENT_PRINCIPAL_NOT_FOUND",
                    "Agent principal not found");
        }
    }

    private String requireActor() {
        String actor = TenantContext.getUserId();
        if (actor == null || actor.isBlank()) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED",
                    "Authentication required");
        }
        return actor;
    }

    private UUID currentUserId() {
        return parseUuid(requireActor());
    }

    private UUID parseUuid(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "A valid UUID is required", e);
        }
    }
}
