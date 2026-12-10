package com.cc01cc.p.xihe.cp.workspace;

import com.cc01cc.p.xihe.cp.auth.CapabilityProjectionService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceMemberService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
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

/**
 * PLAN-0565: workspace membership API (spec/api-members-contract.md §1).
 * Authorization lives entirely in {@link WorkspaceMemberService}; this
 * controller only forwards the path identity and the caller context
 * ({@code TenantContext} user id + instance role, ruling #3).
 */
@RestController
@RequestMapping("/api/v1/workspaces/{workspaceId}")
public class WorkspaceMemberController {

    private final WorkspaceMemberService memberService;

    public WorkspaceMemberController(WorkspaceMemberService memberService) {
        this.memberService = memberService;
    }

    @GetMapping("/members")
    @PreAuthorize("isAuthenticated()")
    public List<MemberView> list(@PathVariable String workspaceId) {
        return memberService.listMembers(workspaceId, TenantContext.getUserId());
    }

    /**
     * task-1562: non-ADMIN member candidates for the add-member live search.
     * Authorization lives in {@link WorkspaceMemberService}; the controller only bounds
     * the needle length and forwards the caller context.
     */
    @GetMapping("/member-candidates")
    @PreAuthorize("isAuthenticated()")
    public List<MemberCandidateView> memberCandidates(@PathVariable String workspaceId,
            @RequestParam(value = "q", required = false) String q) {
        if (q != null && q.length() > 120) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "q must be at most 120 characters");
        }
        return memberService.listMemberCandidates(workspaceId, q, TenantContext.getUserId());
    }

    @PostMapping("/members")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<MemberView> add(@PathVariable String workspaceId,
            @Valid @RequestBody AddMemberRequest request) {
        MemberView view = memberService.addMember(workspaceId, request.username(),
                request.role() == null ? "EDITOR" : request.role(), TenantContext.getUserId());
        return ResponseEntity.status(201).body(view);
    }

    @PatchMapping("/members/{userId}")
    @PreAuthorize("isAuthenticated()")
    public MemberView updateRole(@PathVariable String workspaceId,
            @PathVariable String userId,
            @Valid @RequestBody UpdateMemberRoleRequest request) {
        return memberService.updateMemberRole(workspaceId, userId, request.role(),
                TenantContext.getUserId());
    }

    /**
     * task-52: one member's effective capabilities — the same projection
     * ({@code CapabilityProjectionService.permissionsFor}) that backs {@code GET /api/v1/me/permissions},
     * so the two faces cannot drift. Authorization lives in the service.
     */
    @GetMapping("/members/{userId}/effective-permissions")
    @PreAuthorize("isAuthenticated()")
    public CapabilityProjectionService.SelfPermissions effectivePermissions(
            @PathVariable String workspaceId, @PathVariable String userId) {
        return memberService.effectivePermissions(workspaceId, userId, TenantContext.getUserId());
    }

    @DeleteMapping("/members/{userId}")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<Void> remove(@PathVariable String workspaceId,
            @PathVariable String userId) {
        memberService.removeMember(workspaceId, userId, TenantContext.getUserId());
        return ResponseEntity.noContent().build();
    }

    public record AddMemberRequest(@NotBlank String username, String role) {
    }

    public record UpdateMemberRoleRequest(@NotBlank String role) {
    }
}
