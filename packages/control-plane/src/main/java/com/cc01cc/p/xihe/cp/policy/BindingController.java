package com.cc01cc.p.xihe.cp.policy;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import java.util.List;

@RestController
@RequestMapping("/api/v1/bindings")
public class BindingController {
    private static final String MANAGE_ROLES_GATE =
            "@requesterAuthority.holdsActionAtom('MANAGE_ROLES')";
    private final BindingAdminService bindingAdminService;
    public BindingController(BindingAdminService bindingAdminService) {
        this.bindingAdminService = bindingAdminService;
    }
    @GetMapping
    @PreAuthorize(MANAGE_ROLES_GATE)
    public GrantPresetAdminViews.BindingSetView list(
            @RequestParam(value = "scope", required = false) String scope,
            @RequestParam(value = "scopeId", required = false) String scopeId) {
        return bindingAdminService.list(scope, scopeId);
    }
    public record ReplaceBindingsRequest(List<GrantPresetAdminViews.BindingInput> bindings) {
    }
    @PutMapping
    @PreAuthorize(MANAGE_ROLES_GATE)
    public GrantPresetAdminViews.BindingSetView replace(
            @RequestParam(value = "scope", required = false) String scope,
            @RequestParam(value = "scopeId", required = false) String scopeId,
            @RequestBody ReplaceBindingsRequest request) {
        return bindingAdminService.replace(scope, scopeId,
                request == null ? null : request.bindings());
    }
}
