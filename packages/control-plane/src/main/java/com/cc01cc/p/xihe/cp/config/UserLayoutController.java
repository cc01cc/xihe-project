package com.cc01cc.p.xihe.cp.config;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * task-1867: the user's private layout preference surface.
 *
 * <p>There is no admin read door: another user (even an instance admin) cannot fetch someone
 * else's personal layout. The authenticated principal is the <b>only</b> user id this controller
 * passes to the service, and the workspace routes additionally require membership.</p>
 */
@RestController
@RequestMapping("/api/v1/user-layouts")
public class UserLayoutController {

    private final UserLayoutService layouts;

    public UserLayoutController(UserLayoutService layouts) {
        this.layouts = layouts;
    }

    @GetMapping("/global")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:read", resource = "user-layout:global")
    public ResponseEntity<?> getGlobal() {
        UUID userId = currentUserId();
        if (userId == null) {
            return ProblemDetailsHandler.missingPrincipal("User context is required");
        }
        return ResponseEntity.ok(layouts.getGlobal(userId));
    }

    @PatchMapping("/global")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:write", resource = "user-layout:global")
    public ResponseEntity<?> patchGlobal(@RequestBody(required = false) UserLayoutService.LayoutPatch patch) {
        UUID userId = currentUserId();
        if (userId == null) {
            return ProblemDetailsHandler.missingPrincipal("User context is required");
        }
        return ResponseEntity.ok(layouts.patchGlobal(userId, patch));
    }

    @GetMapping("/workspaces/{workspaceId}")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:read", resource = "user-layout:workspace")
    public ResponseEntity<?> getWorkspace(@PathVariable String workspaceId) {
        UUID userId = currentUserId();
        if (userId == null) {
            return ProblemDetailsHandler.missingPrincipal("User context is required");
        }
        return ResponseEntity.ok(layouts.getWorkspace(userId, uuid(workspaceId, "workspaceId")));
    }

    @PatchMapping("/workspaces/{workspaceId}")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:write", resource = "user-layout:workspace")
    public ResponseEntity<?> patchWorkspace(@PathVariable String workspaceId,
                                            @RequestBody(required = false) UserLayoutService.LayoutPatch patch) {
        UUID userId = currentUserId();
        if (userId == null) {
            return ProblemDetailsHandler.missingPrincipal("User context is required");
        }
        return ResponseEntity.ok(layouts.patchWorkspace(userId, uuid(workspaceId, "workspaceId"), patch));
    }

    private static UUID currentUserId() {
        String value = TenantContext.getUserId();
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException invalid) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "Authenticated user id is not a UUID");
        }
    }

    private static UUID uuid(String value, String field) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException invalid) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    field + " must be a UUID");
        }
    }
}
