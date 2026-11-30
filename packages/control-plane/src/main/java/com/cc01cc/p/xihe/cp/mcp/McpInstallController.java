package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.PolicyChecked;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * task-1676: MCP package installation and binding.
 *
 * <p>All operations are instance-admin only: a package install writes executables into the XH data
 * directory and can later be bound to every workspace. The route set is intentionally separate from
 * the registry CRUD controller so the install workflow does not widen the registry contract.</p>
 */
@RestController
@RequestMapping("/api/v1/instance/mcp")
@PolicyChecked(atom = "cap:instance:admin")
public class McpInstallController {

    private final McpPackageInstallerService installer;

    public McpInstallController(McpPackageInstallerService installer) {
        this.installer = installer;
    }

    @PreAuthorize("@requesterAuthority.holdsCapabilityAtom('instance:admin')")
    @GetMapping("/packages")
    public ResponseEntity<?> list() {
        if (requireActor() == null) {
            return unauthorized();
        }
        try {
            List<McpPackageInstallerService.PackageView> packages = installer.list();
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("packages", packages);
            body.put("count", packages.size());
            body.put("totalBytes", installer.totalBytes());
            return ResponseEntity.ok(body);
        } catch (CpApiException e) {
            return problem(e);
        }
    }

    @PreAuthorize("@requesterAuthority.holdsCapabilityAtom('instance:admin')")
    @PostMapping("/packages")
    public ResponseEntity<?> install(
            @RequestBody(required = false) McpPackageInstallerService.InstallRequest request) {
        String actorUserId = requireActor();
        if (actorUserId == null) {
            return unauthorized();
        }
        try {
            return ResponseEntity.status(HttpStatus.CREATED)
                    .body(installer.install(actorUserId, request));
        } catch (CpApiException e) {
            return problem(e);
        }
    }

    @PreAuthorize("@requesterAuthority.holdsCapabilityAtom('instance:admin')")
    @PostMapping("/install")
    public ResponseEntity<?> installAndBind(@RequestBody(required = false) InstallAndBindRequest request) {
        String actorUserId = requireActor();
        if (actorUserId == null) {
            return unauthorized();
        }
        if (request == null) {
            return problem(new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "request body is required"));
        }
        try {
            McpPackageInstallerService.InstallRequest install =
                    new McpPackageInstallerService.InstallRequest(
                            request.sourceType(), request.source(), request.sha256(), request.expectedId());
            return ResponseEntity.status(HttpStatus.CREATED)
                    .body(installer.installAndBind(actorUserId, install, request.name()));
        } catch (CpApiException e) {
            return problem(e);
        }
    }

    @PreAuthorize("@requesterAuthority.holdsCapabilityAtom('instance:admin')")
    @PostMapping("/packages/{packageId}/bind")
    public ResponseEntity<?> bind(@PathVariable("packageId") String packageId,
                                  @RequestBody(required = false) BindRequest request) {
        String actorUserId = requireActor();
        if (actorUserId == null) {
            return unauthorized();
        }
        try {
            return ResponseEntity.ok(installer.bind(actorUserId, packageId,
                    request == null ? null : request.name()));
        } catch (CpApiException e) {
            return problem(e);
        }
    }

    @PreAuthorize("@requesterAuthority.holdsCapabilityAtom('instance:admin')")
    @PostMapping("/packages/{packageId}/rollback")
    public ResponseEntity<?> rollback(@PathVariable("packageId") String packageId) {
        String actorUserId = requireActor();
        if (actorUserId == null) {
            return unauthorized();
        }
        try {
            return ResponseEntity.ok(installer.rollback(actorUserId, packageId));
        } catch (CpApiException e) {
            return problem(e);
        }
    }

    @PreAuthorize("@requesterAuthority.holdsCapabilityAtom('instance:admin')")
    @DeleteMapping("/packages/{packageId}")
    public ResponseEntity<?> uninstall(@PathVariable("packageId") String packageId) {
        String actorUserId = requireActor();
        if (actorUserId == null) {
            return unauthorized();
        }
        try {
            installer.uninstall(actorUserId, packageId);
            return ResponseEntity.noContent().build();
        } catch (CpApiException e) {
            return problem(e);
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

    private static ResponseEntity<?> problem(CpApiException e) {
        return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
    }

    public record InstallAndBindRequest(
            String sourceType, String source, String sha256, String expectedId, String name) {}

    public record BindRequest(String name) {}
}
