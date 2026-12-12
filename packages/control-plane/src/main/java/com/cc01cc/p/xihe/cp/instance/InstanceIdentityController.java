package com.cc01cc.p.xihe.cp.instance;

import com.cc01cc.p.xihe.cp.auth.service.InstanceIdentityService;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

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
