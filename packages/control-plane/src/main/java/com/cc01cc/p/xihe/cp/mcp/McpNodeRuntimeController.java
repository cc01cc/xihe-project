package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.PolicyChecked;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.runtime.NodeDownloadProxyResolver;
import com.cc01cc.p.xihe.cp.runtime.NodeRuntimeManager;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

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
    private final NodeDownloadProxyResolver proxies;

    public McpNodeRuntimeController(NodeRuntimeManager runtimes,
                                    NodeDownloadProxyResolver proxies) {
        this.runtimes = runtimes;
        this.proxies = proxies;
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

    /** task-1990: readable effective source and instance boundary; no credential value. */
    @PreAuthorize("@requesterAuthority.holdsCapabilityAtom('instance:admin')")
    @GetMapping("/proxy")
    public ResponseEntity<?> proxy() {
        if (requireActor() == null) {
            return unauthorized();
        }
        try {
            return ResponseEntity.ok(proxies.view());
        } catch (CpApiException error) {
            return ProblemDetailsHandler.problemResponse(error.getStatus(), error.getCode(),
                    error.getMessage());
        }
    }

    /** task-1990: writes the instance default/boundary in the task-1989 policy store. */
    @PreAuthorize("@requesterAuthority.holdsCapabilityAtom('instance:admin')")
    @PutMapping("/proxy")
    public ResponseEntity<?> writeProxy(@RequestBody(required = false) ProxyWrite request) {
        String actorUserId = requireActor();
        if (actorUserId == null) {
            return unauthorized();
        }
        if (request == null) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST,
                    "INVALID_REQUEST", "proxy write body is required");
        }
        try {
            return ResponseEntity.ok(proxies.saveDefault(actorUserId, request.defaultSelection(),
                    request.approvedProxyKeys(), request.allowDirect()));
        } catch (CpApiException error) {
            return ProblemDetailsHandler.problemResponse(error.getStatus(), error.getCode(),
                    error.getMessage());
        }
    }

    /** task-1990: saves the proxy registry entry and selects it in one request. */
    @PreAuthorize("@requesterAuthority.holdsCapabilityAtom('instance:admin')")
    @PutMapping("/proxy/entry")
    public ResponseEntity<?> writeProxyEntry(@RequestBody(required = false) ProxyEntryWrite request) {
        String actorUserId = requireActor();
        if (actorUserId == null) {
            return unauthorized();
        }
        if (request == null) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST,
                    "INVALID_REQUEST", "proxy entry body is required");
        }
        try {
            return ResponseEntity.ok(proxies.saveEntryAndDefault(actorUserId,
                    request.proxyKey(), request.label(), request.protocol(), request.host(),
                    request.port(), request.credentialId(), request.noProxy()));
        } catch (CpApiException error) {
            return ProblemDetailsHandler.problemResponse(error.getStatus(), error.getCode(),
                    error.getMessage());
        }
    }

    /** task-1990: never logs/returns the credential value; failures use NODE_PROXY_TEST_FAILED. */
    @PreAuthorize("@requesterAuthority.holdsCapabilityAtom('instance:admin')")
    @PostMapping("/proxy/test")
    public ResponseEntity<?> testProxy(@RequestBody(required = false) ProxyTest request) {
        String actorUserId = requireActor();
        if (actorUserId == null) {
            return unauthorized();
        }
        try {
            return ResponseEntity.ok(proxies.test(actorUserId, request == null ? null
                    : new NodeDownloadProxyResolver.TestCandidate(
                            request.host(), request.port(), request.protocol(),
                            request.credentialId(), request.noProxy())));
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

    public record ProxyWrite(String defaultSelection, List<String> approvedProxyKeys,
                             Boolean allowDirect) {}

    /** task-1990: one form saves the registry entry and the instance default together. */
    public record ProxyEntryWrite(String proxyKey, String label, String protocol, String host,
                                  Integer port, String credentialId, List<String> noProxy) {}

    public record ProxyTest(String host, Integer port, String protocol, String credentialId,
                            List<String> noProxy) {}
}
