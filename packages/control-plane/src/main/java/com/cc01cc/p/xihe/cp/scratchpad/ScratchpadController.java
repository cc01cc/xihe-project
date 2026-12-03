package com.cc01cc.p.xihe.cp.scratchpad;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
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

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/scratchpad/notes")
public class ScratchpadController {

    private final ScratchpadService scratchpadService;
    private final RequesterAuthority requesterAuthority;

    public ScratchpadController(ScratchpadService scratchpadService,
                                RequesterAuthority requesterAuthority) {
        this.scratchpadService = scratchpadService;
        this.requesterAuthority = requesterAuthority;
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping
    public ResponseEntity<?> list(
            @RequestParam(value = "contextWorkspaceId", required = false) String contextWorkspaceId,
            @RequestParam(value = "q", required = false) String query,
            @RequestParam(value = "limit", required = false) Integer limit,
            @RequestParam(value = "state", required = false, defaultValue = "active") String state) {
        try {
            UUID owner = requireActor();
            requireSelfManage();
            UUID context = optionalUuid(contextWorkspaceId);
            boolean recoverable = recoverableState(state);
            List<Map<String, Object>> notes = query == null || query.isBlank()
                    ? scratchpadService.list(
                            ScratchpadService.OWNER_USER, owner, context, recoverable)
                    : scratchpadService.search(
                            ScratchpadService.OWNER_USER, owner, context, query, limit,
                            recoverable);
            return ResponseEntity.ok(Map.of("notes", notes));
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
                    ScratchpadService.OWNER_USER, owner, optionalWorkspace(), body));
        } catch (CpApiException error) {
            return problem(error);
        }
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/{noteId}")
    public ResponseEntity<?> read(@PathVariable String noteId) {
        try {
            UUID owner = requireActor();
            requireSelfManage();
            return ResponseEntity.ok(scratchpadService.read(
                    ScratchpadService.OWNER_USER, owner, parseUuid(noteId)));
        } catch (CpApiException error) {
            return problem(error);
        }
    }

    @PreAuthorize("isAuthenticated()")
    @PatchMapping("/{noteId}")
    public ResponseEntity<?> update(@PathVariable String noteId,
                                    @RequestBody(required = false) Map<String, Object> body) {
        try {
            UUID owner = requireActor();
            requireSelfManage();
            if (body == null || !(body.get("revision") instanceof Number revision)
                    || revision.longValue() < 0
                    || revision.doubleValue() != revision.longValue()) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "revision must be a non-negative integer");
            }
            return ResponseEntity.ok(scratchpadService.update(
                    ScratchpadService.OWNER_USER, owner, parseUuid(noteId),
                    revision.longValue(), null, body));
        } catch (CpApiException error) {
            return problem(error);
        }
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/{noteId}/recover")
    public ResponseEntity<?> recover(@PathVariable String noteId,
                                     @RequestBody(required = false) Map<String, Object> body) {
        try {
            UUID owner = requireActor();
            requireSelfManage();
            return ResponseEntity.ok(scratchpadService.recover(
                    ScratchpadService.OWNER_USER, owner, parseUuid(noteId), body));
        } catch (CpApiException error) {
            return problem(error);
        }
    }

    @PreAuthorize("isAuthenticated()")
    @DeleteMapping("/{noteId}")
    public ResponseEntity<?> delete(@PathVariable String noteId) {
        try {
            UUID owner = requireActor();
            requireSelfManage();
            scratchpadService.delete(
                    ScratchpadService.OWNER_USER, owner, parseUuid(noteId));
            return ResponseEntity.noContent().build();
        } catch (CpApiException error) {
            return problem(error);
        }
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/{noteId}/admin-read")
    public ResponseEntity<?> adminRead(@PathVariable String noteId,
                                       @RequestParam("reason") String reason) {
        try {
            UUID actor = requireActor();
            requesterAuthority.requireActionAtom(ToolFaceRegistry.ACTION_SCRATCHPAD_ADMIN_READ);
            return ResponseEntity.ok(scratchpadService.adminRead(
                    parseUuid(noteId), reason, actor.toString()));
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

    private UUID optionalWorkspace() {
        String workspace = TenantContext.getWorkspaceId();
        return workspace == null || workspace.isBlank() ? null : parseUuid(workspace);
    }

    private UUID optionalUuid(String value) {
        return value == null || value.isBlank() ? null : parseUuid(value);
    }

    private boolean recoverableState(String state) {
        if (state == null || state.isBlank() || "active".equals(state)) {
            return false;
        }
        if ("recoverable".equals(state)) {
            return true;
        }
        throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                "state must be active or recoverable");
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
