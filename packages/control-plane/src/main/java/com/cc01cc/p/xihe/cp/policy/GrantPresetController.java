package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.config.CpApiException;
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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/presets")
public class GrantPresetController {
    private static final String MANAGE_ROLES_GATE =
            "@requesterAuthority.holdsActionAtom('MANAGE_ROLES')";
    private final GrantPresetAdminService roleAdminService;
    private final RequesterAuthority requesterAuthority;
    public GrantPresetController(GrantPresetAdminService roleAdminService, RequesterAuthority requesterAuthority) {
        this.roleAdminService = roleAdminService;
        this.requesterAuthority = requesterAuthority;
    }
    @GetMapping("/catalog")
    @PreAuthorize(MANAGE_ROLES_GATE)
    public GrantPresetAdminViews.CatalogView catalog(
            @RequestParam(value = "locale", required = false) String locale) {
        return roleAdminService.catalog(locale);
    }
    @GetMapping
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<List<GrantPresetAdminViews.RoleView>> list(
            @RequestParam(value = "workspaceId", required = false) String workspaceId) {
        if (requesterAuthority.holdsActionAtom(ToolFaceRegistry.ACTION_MANAGE_ROLES)) {
            return ResponseEntity.ok(roleAdminService.list());
        }
        UUID subject = requesterAuthority.currentSubjectId();
        UUID workspace = parseWorkspaceId(workspaceId);
        boolean instanceTier = requesterAuthority.holdsActionAtom(
                ToolFaceRegistry.ACTION_MANAGE_AGENT_PRINCIPALS);
        boolean workspaceTier = workspace != null && requesterAuthority.holdsActionAtom(subject,
                ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_AGENTS, workspace);
        if (!instanceTier && !workspaceTier) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "MANAGE_ROLES, MANAGE_AGENT_PRINCIPALS or MANAGE_WORKSPACE_AGENTS in the "
                            + "authorizing workspace is required to read role candidates");
        }
        return ResponseEntity.ok(roleAdminService.listAgentBindable());
    }
    @PostMapping
    @PreAuthorize(MANAGE_ROLES_GATE)
    public ResponseEntity<GrantPresetAdminViews.RoleView> create(
            @RequestBody GrantPresetAdminViews.RoleCreate request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(roleAdminService.create(request));
    }
    @PatchMapping("/{presetId}")
    @PreAuthorize(MANAGE_ROLES_GATE)
    public GrantPresetAdminViews.RoleView update(@PathVariable UUID presetId,
                                          @RequestBody GrantPresetAdminViews.PresetUpdate request) {
        return roleAdminService.update(presetId, request);
    }
    @DeleteMapping("/{presetId}")
    @PreAuthorize(MANAGE_ROLES_GATE)
    public ResponseEntity<Void> delete(@PathVariable UUID presetId) {
        roleAdminService.delete(presetId);
        return ResponseEntity.noContent().build();
    }
    private static UUID parseWorkspaceId(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "A valid workspaceId is required", e);
        }
    }
}
