package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import java.util.List;

@RestController
@RequestMapping("/api/v1/principal-grants")
public class PrincipalGrantController {
    public record AtomBody(String actionClass, String resource) {}
    public record PatchBody(List<AtomBody> add, List<AtomBody> remove) {}
    private final PrincipalGrantAdminService adminService;
    public PrincipalGrantController(PrincipalGrantAdminService adminService) {
        this.adminService = adminService;
    }
    @PreAuthorize("hasAuthority('cap:instance:admin')")
    @GetMapping("/{username}")
    public ResponseEntity<?> read(@PathVariable String username) {
        if (!authenticated()) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.UNAUTHORIZED,
                    "AUTHORIZATION_REQUIRED", "Authentication required");
        }
        try {
            return ResponseEntity.ok(adminService.read(username));
        } catch (CpApiException e) {
            return problem(e);
        }
    }
    @PreAuthorize("hasAuthority('cap:instance:admin')")
    @PatchMapping("/{username}")
    public ResponseEntity<?> patch(@PathVariable String username,
                                   @RequestBody(required = false) PatchBody body) {
        String actorUserId = TenantContext.getUserId();
        if (actorUserId == null || actorUserId.isBlank()) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.UNAUTHORIZED,
                    "AUTHORIZATION_REQUIRED", "Authentication required");
        }
        if (body == null) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "A body with add and/or remove is required");
        }
        try {
            return ResponseEntity.ok(adminService.patch(actorUserId, username,
                    toInputs(body.add()), toInputs(body.remove())));
        } catch (CpApiException e) {
            return problem(e);
        }
    }
    private static boolean authenticated() {
        String actorUserId = TenantContext.getUserId();
        return actorUserId != null && !actorUserId.isBlank();
    }
    private static List<PrincipalGrantAdminService.AtomInput> toInputs(List<AtomBody> atoms) {
        return atoms == null ? null
                : atoms.stream()
                        .map(atom -> atom == null ? null
                                : new PrincipalGrantAdminService.AtomInput(
                                        atom.actionClass(), atom.resource()))
                        .toList();
    }
    private static ResponseEntity<?> problem(CpApiException e) {
        return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
    }
}
