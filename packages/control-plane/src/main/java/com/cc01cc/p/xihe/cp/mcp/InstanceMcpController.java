package com.cc01cc.p.xihe.cp.mcp;

import static com.cc01cc.p.xihe.cp.mcp.InstanceMcpRegistryTypes.InstanceMcpServerView;
import static com.cc01cc.p.xihe.cp.mcp.InstanceMcpRegistryTypes.UpsertRequest;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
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
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * task-1493 (tool-and-mcp-design §7): the instance MCP registry controller —
 * {@code GET/POST /api/v1/instance/mcp}, {@code PATCH/DELETE /api/v1/instance/mcp/{name}} and
 * {@code POST /api/v1/instance/mcp/{name}/probe}.
 *
 * <p>All five operations sit behind the instance-admin capability atom
 * ({@code cap:instance:admin}) — the registry carries outbound endpoints and credential references,
 * so the read face is gated the same way as the write face. The path key is the registry
 * {@code name}; a UUID is accepted as a convenience address for clients that carry the row id, and a
 * name is always accepted. Every write records a durable audit row with metadata only (never the
 * endpoint query string or credential material).</p>
 */
@RestController
@RequestMapping("/api/v1/instance/mcp")
public class InstanceMcpController {

    private final InstanceMcpRegistryService registry;
    private final InstanceMcpProbeService probe;
    private final AuditLogger audit;

    public InstanceMcpController(InstanceMcpRegistryService registry,
                                 InstanceMcpProbeService probe,
                                 AuditLogger audit) {
        this.registry = registry;
        this.probe = probe;
        this.audit = audit;
    }

    @PreAuthorize("@requesterAuthority.holdsCapabilityAtom('instance:admin')")
    @GetMapping
    public ResponseEntity<?> list() {
        if (requireActor() == null) {
            return unauthorized();
        }
        try {
            List<InstanceMcpServerView> servers = registry.list();
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("servers", servers);
            body.put("count", servers.size());
            return ResponseEntity.ok(body);
        } catch (CpApiException e) {
            return problem(e);
        }
    }

    @PreAuthorize("@requesterAuthority.holdsCapabilityAtom('instance:admin')")
    @PostMapping
    public ResponseEntity<?> create(@RequestBody(required = false) UpsertRequest request) {
        String actorUserId = requireActor();
        if (actorUserId == null) {
            return unauthorized();
        }
        try {
            return ResponseEntity.status(HttpStatus.CREATED).body(registry.create(actorUserId, request));
        } catch (CpApiException e) {
            return problem(e);
        }
    }

    @PreAuthorize("@requesterAuthority.holdsCapabilityAtom('instance:admin')")
    @PatchMapping("/{name}")
    public ResponseEntity<?> update(@PathVariable("name") String name,
                                    @RequestBody(required = false) UpsertRequest request) {
        String actorUserId = requireActor();
        if (actorUserId == null) {
            return unauthorized();
        }
        try {
            return ResponseEntity.ok(registry.update(actorUserId, name, request));
        } catch (CpApiException e) {
            return problem(e);
        }
    }

    @PreAuthorize("@requesterAuthority.holdsCapabilityAtom('instance:admin')")
    @DeleteMapping("/{name}")
    public ResponseEntity<?> delete(@PathVariable("name") String name) {
        String actorUserId = requireActor();
        if (actorUserId == null) {
            return unauthorized();
        }
        try {
            registry.delete(actorUserId, name);
            return ResponseEntity.noContent().build();
        } catch (CpApiException e) {
            return problem(e);
        }
    }

    @PreAuthorize("@requesterAuthority.holdsCapabilityAtom('instance:admin')")
    @PostMapping("/{name}/probe")
    public ResponseEntity<?> probe(@PathVariable("name") String name) {
        if (requireActor() == null) {
            return unauthorized();
        }
        try {
            InstanceMcpServer row = registry.require(name);
            InstanceMcpProbeService.ProbeOutcome outcome = probe.probe(row);
            audit.record("instance-mcp", row.getName(), "probe",
                    "result=" + outcome.result() + " status="
                            + (outcome.status() == null ? "-" : outcome.status()));
            return ResponseEntity.ok(new InstanceMcpProbeService.ProbeView(
                    row.getName(), outcome.result(), outcome.status(), outcome.detail(), Instant.now()));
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
