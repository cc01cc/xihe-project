package com.cc01cc.p.xihe.cp.instance;

import com.cc01cc.p.xihe.cp.auth.service.InstanceIdentityService;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The admin identity card at {@code GET /api/v1/instance/identity}.
 *
 * <p>The admin identity card is exactly {@code {instanceId, createdAt, schemaVersion}}; module
 * versions stay on {@code GET /api/v1/version}, {@code ownerPrincipalId} and the boot-time env
 * override are deliberately absent. {@code schemaVersion} is always null in this release
 * (the read DTO does not produce it yet). The route is gated by the instance-scope
 * {@code READ_INSTANCE_CONTENT} action atom; a missing/invalid credential is answered by the JWT
 * filter (401) before this method runs.
 */
@RestController
@RequestMapping("/api/v1/instance")
public class InstanceIdentityController {

    public record InstanceIdentityView(String instanceId, String createdAt, String schemaVersion) {}

    private final InstanceIdentityService identity;

    public InstanceIdentityController(InstanceIdentityService identity) {
        this.identity = identity;
    }

    @PreAuthorize("@requesterAuthority.holdsActionAtom('READ_INSTANCE_CONTENT')")
    @GetMapping("/identity")
    public ResponseEntity<InstanceIdentityView> get() {
        return ResponseEntity.ok(new InstanceIdentityView(
                identity.instanceId().toString(),
                identity.createdAt().toString(),
                InstanceIdentityService.SCHEMA_VERSION));
    }
}
