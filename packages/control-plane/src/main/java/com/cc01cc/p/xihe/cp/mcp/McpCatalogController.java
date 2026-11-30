package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.PolicyChecked;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * task-1677: curated MCP catalog and one-click add.
 *
 * <p>Read and write are instance-admin only for the same reason as the registry: the catalog is a
 * curated outbound surface and adding an entry creates a registry row that every workspace
 * inherits.</p>
 */
@RestController
@RequestMapping("/api/v1/instance/mcp/catalog")
@PolicyChecked(atom = "cap:instance:admin")
public class McpCatalogController {

    private final McpCatalogService catalog;

    public McpCatalogController(McpCatalogService catalog) {
        this.catalog = catalog;
    }

    @PreAuthorize("@requesterAuthority.holdsCapabilityAtom('instance:admin')")
    @GetMapping
    public ResponseEntity<?> list() {
        if (requireActor() == null) {
            return unauthorized();
        }
        try {
            return ResponseEntity.ok(catalog.catalog());
        } catch (CpApiException e) {
            return problem(e);
        }
    }

    @PreAuthorize("@requesterAuthority.holdsCapabilityAtom('instance:admin')")
    @PostMapping("/{catalogId}/add")
    public ResponseEntity<?> add(@PathVariable("catalogId") String catalogId,
                                 @RequestBody(required = false) McpCatalogService.AddRequest request) {
        String actorUserId = requireActor();
        if (actorUserId == null) {
            return unauthorized();
        }
        try {
            return ResponseEntity.status(HttpStatus.CREATED)
                    .body(catalog.add(actorUserId, catalogId, request));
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
}
