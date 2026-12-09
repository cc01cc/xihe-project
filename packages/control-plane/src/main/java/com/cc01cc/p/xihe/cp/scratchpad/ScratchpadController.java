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
import org.springframework.web.bind.annotation.PatchMapping;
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
 * task-2205: one private container, many independent notebooks.
 *
 * <p>The human owner is derived from the authenticated caller. Agents reach the same notebooks
 * through CP-owned MCP tools. No route accepts an owner or container id.</p>
 */
@RestController
@RequestMapping("/api/v1/scratchpad/notebooks")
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
    public ResponseEntity<?> list(
            @RequestParam(value = "includeArchived", required = false, defaultValue = "false")
            boolean includeArchived) {
        try {
            UUID owner = requireActor();
            requireSelfManage();
            return ResponseEntity.ok(scratchpadService.list(
                    ScratchpadService.OWNER_USER, owner, includeArchived));
        } catch (CpApiException error) {
            return problem(error);
        }
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping
    public ResponseEntity<?> create(@RequestBody(required = false) Map<String, Object> body) {
        try {
            UUID owner = requireActor();
            requireSelfManage();
            return ResponseEntity.status(HttpStatus.CREATED).body(scratchpadService.create(
                    ScratchpadService.OWNER_USER, owner,
                    ScratchpadWire.request(body, ScratchpadService.CREATE_KEYS)));
        } catch (CpApiException error) {
            return problem(error);
        }
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/{notebookId}")
    public ResponseEntity<?> readOne(@PathVariable String notebookId) {
        try {
            UUID owner = requireActor();
            requireSelfManage();
            return ResponseEntity.ok(scratchpadService.export(
                    ScratchpadService.OWNER_USER, owner, parseUuid(notebookId)));
        } catch (CpApiException error) {
            return problem(error);
        }
    }

    @PreAuthorize("isAuthenticated()")
    @PatchMapping("/{notebookId}")
    public ResponseEntity<?> save(@PathVariable String notebookId,
                                  @RequestBody(required = false) Map<String, Object> body) {
        try {
            UUID owner = requireActor();
            requireSelfManage();
            return ResponseEntity.ok(scratchpadService.save(
                    ScratchpadService.OWNER_USER, owner, parseUuid(notebookId),
                    ScratchpadWire.request(body, ScratchpadService.SAVE_KEYS)));
        } catch (CpApiException error) {
            return problem(error);
        }
    }

    /**
     * Own reads page the requested notebook. When the notebook belongs to another user, the
     * response is the same disclosure-gated export as before: masked decisions return metadata
     * with no body; a non-Owner is refused before any body is read.
     */
    @PreAuthorize("isAuthenticated()")
    @GetMapping("/{notebookId}/read")
    public ResponseEntity<?> read(
            @PathVariable String notebookId,
            @RequestParam(value = "mode", required = false, defaultValue = "lines") String mode,
            @RequestParam(value = "fromLine", required = false) Integer fromLine,
            @RequestParam(value = "fromParagraph", required = false) Integer fromParagraph,
            @RequestParam(value = "maxLines", required = false) Integer maxLines,
            @RequestParam(value = "maxParagraphs", required = false) Integer maxParagraphs,
            @RequestParam(value = "everyN", required = false) Integer everyN,
            @RequestParam(value = "query", required = false) String query,
            @RequestParam(value = "cursorRevision", required = false) Long cursorRevision,
            @RequestParam(value = "cursorLine", required = false) Integer cursorLine,
            @RequestParam(value = "cursorParagraph", required = false) Integer cursorParagraph,
            @RequestParam(value = "agentPrincipalId", required = false) String agentPrincipalId,
            @RequestParam(value = "reason", required = false) String reason) {
        try {
            UUID actor = requireActor();
            UUID id = parseUuid(notebookId);
            ScratchpadService.ReadableNotebook readable = scratchpadService
                    .findReadableNotebook(id)
                    .orElseThrow(ScratchpadWire::notFound);
            UUID owner = readable.container().getOwnerPrincipalId();
            if (ScratchpadService.OWNER_USER.equals(
                    readable.container().getOwnerPrincipalType()) && owner.equals(actor)) {
                requireSelfManage();
                Map<String, Object> request = readRequest(
                        mode, fromLine, fromParagraph, maxLines, maxParagraphs, everyN,
                        query, cursorRevision, cursorLine, cursorParagraph);
                return ResponseEntity.ok(scratchpadService.read(
                        ScratchpadService.OWNER_USER, owner, id, request));
            }
            if (!ScratchpadService.OWNER_USER.equals(
                    readable.container().getOwnerPrincipalType())) {
                throw ScratchpadWire.notFound();
            }
            UUID agent = parseRequiredAgent(agentPrincipalId);
            OwnerContentDisclosure.ResourceFact fact = new OwnerContentDisclosure.ResourceFact(
                    owner, agent, ScratchpadService.RESOURCE_TYPE, notebookId, reason);
            OwnerContentDisclosure.ReadResult<Map<String, Object>> disclosure =
                    ownerContentDisclosure.readOrMask(fact, actor,
                            () -> scratchpadService.export(
                                    ScratchpadService.OWNER_USER, owner, id));
            Map<String, Object> view = disclosure.decision().masked()
                    ? scratchpadService.metadata(ScratchpadService.OWNER_USER, owner, id)
                    : disclosure.content();
            return ResponseEntity.ok(ScratchpadWire.disclosureView(
                    view, disclosure.decision().masked(), disclosure.decision().maskedReason()));
        } catch (CpApiException error) {
            return problem(error);
        }
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/{notebookId}/append")
    public ResponseEntity<?> append(@PathVariable String notebookId,
                                    @RequestBody(required = false) Map<String, Object> body) {
        try {
            UUID owner = requireActor();
            requireSelfManage();
            return ResponseEntity.ok(scratchpadService.append(
                    ScratchpadService.OWNER_USER, owner, parseUuid(notebookId),
                    ScratchpadWire.request(body, ScratchpadService.APPEND_KEYS)));
        } catch (CpApiException error) {
            return problem(error);
        }
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/{notebookId}/replace-range")
    public ResponseEntity<?> replaceRange(@PathVariable String notebookId,
                                          @RequestBody(required = false)
                                          Map<String, Object> body) {
        try {
            UUID owner = requireActor();
            requireSelfManage();
            return ResponseEntity.ok(scratchpadService.replaceRange(
                    ScratchpadService.OWNER_USER, owner, parseUuid(notebookId),
                    ScratchpadWire.request(body, ScratchpadService.REPLACE_KEYS)));
        } catch (CpApiException error) {
            return problem(error);
        }
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/{notebookId}/clear")
    public ResponseEntity<?> clear(@PathVariable String notebookId,
                                   @RequestBody(required = false) Map<String, Object> body) {
        try {
            UUID owner = requireActor();
            requireSelfManage();
            return ResponseEntity.ok(scratchpadService.clear(
                    ScratchpadService.OWNER_USER, owner, parseUuid(notebookId),
                    ScratchpadWire.request(body, ScratchpadService.CLEAR_KEYS)));
        } catch (CpApiException error) {
            return problem(error);
        }
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/{notebookId}/archive")
    public ResponseEntity<?> archive(@PathVariable String notebookId,
                                     @RequestBody(required = false) Map<String, Object> body) {
        try {
            UUID owner = requireActor();
            requireSelfManage();
            return ResponseEntity.ok(scratchpadService.archive(
                    ScratchpadService.OWNER_USER, owner, parseUuid(notebookId),
                    ScratchpadWire.request(body, ScratchpadService.ARCHIVE_KEYS)));
        } catch (CpApiException error) {
            return problem(error);
        }
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/{notebookId}/restore")
    public ResponseEntity<?> restore(@PathVariable String notebookId,
                                     @RequestBody(required = false) Map<String, Object> body) {
        try {
            UUID owner = requireActor();
            requireSelfManage();
            return ResponseEntity.ok(scratchpadService.restore(
                    ScratchpadService.OWNER_USER, owner, parseUuid(notebookId),
                    ScratchpadWire.request(body, ScratchpadService.RESTORE_KEYS)));
        } catch (CpApiException error) {
            return problem(error);
        }
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/{notebookId}/import")
    public ResponseEntity<?> importFile(@PathVariable String notebookId,
                                        @RequestBody(required = false)
                                        Map<String, Object> body) {
        try {
            UUID owner = requireActor();
            requireSelfManage();
            return ResponseEntity.ok(scratchpadService.importFile(
                    ScratchpadService.OWNER_USER, owner, parseUuid(notebookId),
                    requireWorkspaceContext(),
                    ScratchpadWire.request(body, ScratchpadService.IMPORT_KEYS)));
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

    private static Map<String, Object> readRequest(
            String mode, Integer fromLine, Integer fromParagraph, Integer maxLines,
            Integer maxParagraphs, Integer everyN, String query, Long cursorRevision,
            Integer cursorLine, Integer cursorParagraph) {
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
        return request;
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
