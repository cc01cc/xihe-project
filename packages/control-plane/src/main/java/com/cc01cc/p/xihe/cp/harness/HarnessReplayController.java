package com.cc01cc.p.xihe.cp.harness;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.PolicyChecked;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** Replays one imported harness session from its CP-owned raw snapshot. */
@RestController
@RequestMapping("/api/v1/harness/sessions/{sourceSessionId}/replay")
public class HarnessReplayController {

    private static final String REPLAY_ATOM = ToolFaceRegistry.ACTION_WRITE_WORKSPACE_CONTENT;

    private final HarnessReplayService replay;
    private final RequesterAuthority requesterAuthority;

    public HarnessReplayController(
            HarnessReplayService replay, RequesterAuthority requesterAuthority) {
        this.replay = replay;
        this.requesterAuthority = requesterAuthority;
    }

    @PostMapping
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:WRITE_WORKSPACE_CONTENT")
    public HarnessReplayService.ReplayResult replay(
            @PathVariable String sourceSessionId) {
        UUID workspaceId = workspaceId();
        String actor = actor();
        requesterAuthority.requireActionAtom(REPLAY_ATOM);
        try {
            return replay.replay(workspaceId, sourceSessionId, actor);
        } catch (HarnessReplayException error) {
            throw new CpApiException(
                    HttpStatus.CONFLICT, error.code(), error.getMessage());
        }
    }

    private static UUID workspaceId() {
        String value = TenantContext.getWorkspaceId();
        if (value == null || value.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST,
                    "WORKSPACE_CONTEXT_REQUIRED", "Workspace context is required");
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException error) {
            throw new CpApiException(HttpStatus.BAD_REQUEST,
                    "INVALID_WORKSPACE_ID", "Workspace context must be a UUID", error);
        }
    }

    private static String actor() {
        String value = TenantContext.getUserId();
        if (value == null || value.isBlank()) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED,
                    "AUTHORIZATION_REQUIRED", "Authentication required");
        }
        return value;
    }
}
