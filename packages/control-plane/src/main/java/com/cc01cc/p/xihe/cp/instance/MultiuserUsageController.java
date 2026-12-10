package com.cc01cc.p.xihe.cp.instance;

import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.auth.service.MultiuserUsageService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.UUID;

/**
 * MULTIUSER-001 reads: the instance overview (admins) and the caller's own usage.
 *
 * <p>The admin route reports aggregate counts plus the configured limits; the self route reports
 * one principal's {@code workspaces / activeSessions / blobBytes / harnessImportBytes}. Both are
 * pure reads over authoritative tables, so no second usage record exists.</p>
 */
@RestController
@RequestMapping("/api/v1")
public class MultiuserUsageController {

    private final MultiuserUsageService usage;

    public MultiuserUsageController(MultiuserUsageService usage) {
        this.usage = usage;
    }

    @GetMapping("/instance/user-usage")
    @org.springframework.security.access.prepost.PreAuthorize("hasAuthority('cap:instance:admin')")
    public MultiuserUsageService.InstanceUsage instanceUsage() {
        return usage.instanceUsage();
    }

    @GetMapping("/me/usage")
    public MultiuserUsageService.Usage me() {
        String userId = TenantContext.getUserId();
        if (userId == null || userId.isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED");
        }
        try {
            return usage.usageFor(UUID.fromString(userId));
        } catch (IllegalArgumentException malformed) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED");
        }
    }
}
