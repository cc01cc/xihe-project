package com.cc01cc.p.xihe.cp.scratchpad;

import com.cc01cc.p.xihe.cp.agent.OwnerContentDisclosure;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * D-2006/task-2010: one notebook, one owner. The owner is the authenticated human here; an
 * Agent reaches the same document through the CP-owned MCP tools, where the run derives the
 * effective owner. No route accepts a client-supplied owner or note id.
 */
@RestController
@RequestMapping("/api/v1/scratchpad/notebook")
public class ScratchpadController {

    private final ScratchpadService scratchpadService;
    private final RequesterAuthority requesterAuthority;
    private final OwnerContentDisclosure ownerContentDisclosure;

    public ScratchpadController(ScratchpadService scratchpadService,
                                RequesterAuthority requesterAuthority,
                                OwnerContentDisclosure ownerContentDisclosure) {
        this.scratchpadService = scratchpadService;
        this.requesterAuthority = requesterAuthority;
        this.ownerContentDisclosure = ownerContentDisclosure;
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping
    public ResponseEntity<?> metadata() {
        try {
            UUID owner = requireActor();
            requireSelfManage();
            return ResponseEntity.ok(scratchpadService.metadata(
                    ScratchpadService.OWNER_USER, owner));
        } catch (CpApiException error) {
            return problem(error);
        }
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/export")
    public ResponseEntity<?> export() {
        try {
            UUID owner = requireActor();
            requireSelfManage();
            return ResponseEntity.ok(scratchpadService.export(
                    ScratchpadService.OWNER_USER, owner));
        } catch (CpApiException error) {
            return problem(error);
        }
    }

    /**
     * task-2001: one notebook body by persisted id. The target user comes from the notebook row;
     * only the Agent principal used for the disclosure decision is supplied as authorization
     * context. The existing self-read routes above remain unchanged.
     */
    @PreAuthorize("isAuthenticated()")
    @GetMapping(value = "/read", params = "notebookId")
    public ResponseEntity<?> readOne(
            @RequestParam("notebookId") String notebookId,
            @RequestParam(value = "agentPrincipalId", required = false) String agentPrincipalId,
            @RequestParam(value = "reason", required = false) String reason) {
        try {
            UUID actor = requireActor();
            UUID id = parseUuid(notebookId);
            var notebook = scratchpadService.findReadableNotebook(id)
                    .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                            "SCRATCHPAD_NOTEBOOK_NOT_FOUND", "Scratchpad notebook not found"));
            if (!ScratchpadService.OWNER_USER.equals(notebook.getOwnerPrincipalType())) {
                throw new CpApiException(HttpStatus.NOT_FOUND,
                        "SCRATCHPAD_NOTEBOOK_NOT_FOUND", "Scratchpad notebook not found");
            }
            UUID owner = notebook.getOwnerPrincipalId();
            UUID agent = owner.equals(actor)
                    ? actor
                    : parseRequiredAgent(agentPrincipalId);
            OwnerContentDisclosure.ResourceFact fact = new OwnerContentDisclosure.ResourceFact(
                    owner, agent, ScratchpadService.RESOURCE_TYPE, notebookId, reason);
            OwnerContentDisclosure.ReadResult<Map<String, Object>> disclosure =
                    ownerContentDisclosure.readOrMask(fact, actor,
                            () -> scratchpadService.export(ScratchpadService.OWNER_USER, owner));
            Map<String, Object> view = disclosure.decision().masked()
                    ? scratchpadService.metadata(ScratchpadService.OWNER_USER, owner)
                    : disclosure.content();
            return ResponseEntity.ok(ScratchpadWire.disclosureView(
                    view, disclosure.decision().masked(), disclosure.decision().maskedReason()));
        } catch (CpApiException error) {
            return problem(error);
        }
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping(value = "/read", params = "!notebookId")
    public ResponseEntity<?> read(
            @RequestParam(value = "mode", required = false, defaultValue = "lines") String mode,
            @RequestParam(value = "fromLine", required = false) Integer fromLine,
            @RequestParam(value = "fromParagraph", required = false) Integer fromParagraph,
            @RequestParam(value = "maxLines", required = false) Integer maxLines,
            @RequestParam(value = "maxParagraphs", required = false) Integer maxParagraphs,
            @RequestParam(value = "everyN", required = false) Integer everyN,
            @RequestParam(value = "query", required = false) String query,
            @RequestParam(value = "cursorRevision", required = false) Long cursorRevision,
            @RequestParam(value = "cursorLine", required = false) Integer cursorLine,
            @RequestParam(value = "cursorParagraph", required = false) Integer cursorParagraph) {
        try {
            UUID owner = requireActor();
            requireSelfManage();
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("mode", mode);
            putIfPresent(request, "fromLine", fromLine);
            putIfPresent(request, "fromParagraph", fromParagraph);
            putIfPresent(request, "maxLines", maxLines);
            putIfPresent(request, "maxParagraphs", maxParagraphs);
            putIfPresent(request, "everyN", everyN);
            putIfPresent(request, "query", query);
            putIfPresent(request, "cursorRevision", cursorRevision);
            putIfPresent(request, "cursorLine", cursorLine);
            putIfPresent(request, "cursorParagraph", cursorParagraph);
            return ResponseEntity.ok(scratchpadService.read(
                    ScratchpadService.OWNER_USER, owner, request));
        } catch (CpApiException error) {
            return problem(error);
        }
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/append")
    public ResponseEntity<?> append(@RequestBody(required = false) Map<String, Object> body) {
        try {
            UUID owner = requireActor();
            requireSelfManage();
            return ResponseEntity.ok(scratchpadService.append(
                    ScratchpadService.OWNER_USER, owner, ScratchpadWire.writeRequest(body)));
        } catch (CpApiException error) {
            return problem(error);
        }
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/replace-range")
    public ResponseEntity<?> replaceRange(@RequestBody(required = false) Map<String, Object> body) {
        try {
            UUID owner = requireActor();
            requireSelfManage();
            return ResponseEntity.ok(scratchpadService.replaceRange(
                    ScratchpadService.OWNER_USER, owner, ScratchpadWire.writeRequest(body)));
        } catch (CpApiException error) {
            return problem(error);
        }
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/clear")
    public ResponseEntity<?> clear(@RequestBody(required = false) Map<String, Object> body) {
        try {
            UUID owner = requireActor();
            requireSelfManage();
            return ResponseEntity.ok(scratchpadService.clear(
                    ScratchpadService.OWNER_USER, owner, ScratchpadWire.writeRequest(body)));
        } catch (CpApiException error) {
            return problem(error);
        }
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/import")
    public ResponseEntity<?> importFile(@RequestBody(required = false) Map<String, Object> body) {
        try {
            UUID owner = requireActor();
            requireSelfManage();
            return ResponseEntity.ok(scratchpadService.importFile(
                    ScratchpadService.OWNER_USER, owner, requireWorkspaceContext(),
                    ScratchpadWire.writeRequest(body)));
        } catch (CpApiException error) {
            return problem(error);
        }
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/{notebookId}/admin-read")
    public ResponseEntity<?> adminRead(
            @PathVariable String notebookId,
            @RequestParam("reason") String reason) {
        try {
            UUID actor = requireActor();
            requesterAuthority.requireActionAtom(ToolFaceRegistry.ACTION_SCRATCHPAD_ADMIN_READ);
            return ResponseEntity.ok(scratchpadService.adminRead(
                    parseUuid(notebookId), reason, actor.toString()));
        } catch (CpApiException error) {
            return problem(error);
        }
    }

    private void requireSelfManage() {
        requesterAuthority.requireActionAtom(ToolFaceRegistry.ACTION_SCRATCHPAD_SELF_MANAGE);
    }

    private UUID requireActor() {
        String actor = TenantContext.getUserId();
        if (actor == null || actor.isBlank()) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED",
                    "Authentication required");
        }
        return parseUuid(actor);
    }

    private UUID requireWorkspaceContext() {
        String workspace = TenantContext.getWorkspaceId();
        if (workspace == null || workspace.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_WORKSPACE_ID",
                    "Importing a file requires an active workspace context");
        }
        return parseUuid(workspace);
    }

    private UUID parseRequiredAgent(String value) {
        if (value == null || value.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "agentPrincipalId is required when the notebook belongs to another user");
        }
        return parseUuid(value);
    }

    private static void putIfPresent(Map<String, Object> target, String key, Object value) {
        if (value != null) {
            target.put(key, value);
        }
    }

    private UUID parseUuid(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException | NullPointerException error) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "A valid UUID is required", error);
        }
    }

    private ResponseEntity<?> problem(CpApiException error) {
        return ProblemDetailsHandler.problemResponse(
                error.getStatus(), error.getCode(), error.getMessage());
    }
}
