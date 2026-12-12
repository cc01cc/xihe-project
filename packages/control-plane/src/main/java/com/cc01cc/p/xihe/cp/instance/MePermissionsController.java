package com.cc01cc.p.xihe.cp.instance;

import com.cc01cc.p.xihe.cp.auth.CapabilityProjectionService;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/me")
public class MePermissionsController {
    private final CapabilityProjectionService projection;
    public MePermissionsController(CapabilityProjectionService projection) {
        this.projection = projection;
    }
    @GetMapping("/permissions")
    @PreAuthorize("isAuthenticated()")
    public CapabilityProjectionService.SelfPermissions permissions() {
        String userId = TenantContext.getUserId();
        return projection.permissionsFor(userId == null ? null : java.util.UUID.fromString(userId));
    }
}
