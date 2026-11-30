package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.PolicyChecked;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.runtime.NodeRuntimeManager;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Instance-admin runtime manager used by local stdio MCP packages.
 *
 * <p>Status is readable at any time. Installation is a separate explicit POST with
 * {@code confirm=true}; the service never downloads at startup or as a side effect of a read.</p>
 */
@RestController
@RequestMapping("/api/v1/instance/mcp/runtimes/node")
@PolicyChecked(atom = "cap:instance:admin")
public class McpNodeRuntimeController {

    private final NodeRuntimeManager runtimes;

    public McpNodeRuntimeController(NodeRuntimeManager runtimes) {
        this.runtimes = runtimes;
    }

    @PreAuthorize("@requesterAuthority.holdsCapabilityAtom('instance:admin')")
    @GetMapping
    public ResponseEntity<?> status() {
        if (requireActor() == null) {
            return unauthorized();
        }
        return ResponseEntity.ok(runtimes.status());
    }

    @PreAuthorize("@requesterAuthority.holdsCapabilityAtom('instance:admin')")
    @PostMapping("/install")
    public ResponseEntity<?> install(@RequestBody(required = false) InstallRequest request) {
        String actorUserId = requireActor();
        if (actorUserId == null) {
            return unauthorized();
        }
        if (request == null || !request.confirm()) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST,
                    "RUNTIME_INSTALL_CONFIRMATION_REQUIRED",
                    "Set confirm=true after reviewing the downloaded Node runtime version and size.");
        }
        try {
            return ResponseEntity.ok(runtimes.install(actorUserId));
        } catch (CpApiException error) {
            return ProblemDetailsHandler.problemResponse(error.getStatus(), error.getCode(),
                    error.getMessage());
        }
    }

    @PreAuthorize("@requesterAuthority.holdsCapabilityAtom('instance:admin')")
    @DeleteMapping
    public ResponseEntity<?> uninstall() {
        String actorUserId = requireActor();
        if (actorUserId == null) {
            return unauthorized();
        }
        try {
            return ResponseEntity.ok(runtimes.uninstall(actorUserId));
        } catch (CpApiException error) {
            return ProblemDetailsHandler.problemResponse(error.getStatus(), error.getCode(),
                    error.getMessage());
        }
    }

    private static String requireActor() {
        String actorUserId = TenantContext.getUserId();
        return actorUserId == null || actorUserId.isBlank() ? null : actorUserId;
    }

    private static ResponseEntity<?> unauthorized() {
        return ProblemDetailsHandler.problemResponse(HttpStatus.UNAUTHORIZED,
                "AUTHORIZATION_REQUIRED", "Authentication required");
    }

    public record InstallRequest(boolean confirm) {}
}
