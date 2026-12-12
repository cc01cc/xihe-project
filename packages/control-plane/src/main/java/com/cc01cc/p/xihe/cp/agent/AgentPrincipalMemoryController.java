package com.cc01cc.p.xihe.cp.agent;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.principal.entity.AgentMemory;
import com.cc01cc.p.xihe.cp.principal.service.AgentMemoryService;
import com.cc01cc.p.xihe.cp.principal.service.AgentMemoryWriteAuthorizer;
import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.principal.service.MemoryExportService;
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

@RestController
@RequestMapping("/api/v1/agent-principals/{principalId}/memories")
public class AgentPrincipalMemoryController {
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
    private void requireMemoryWrite(UUID workspace, UUID principal) {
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
