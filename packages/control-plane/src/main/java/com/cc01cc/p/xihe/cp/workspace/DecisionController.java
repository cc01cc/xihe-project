package com.cc01cc.p.xihe.cp.workspace;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.PolicyChecked;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.workspace.entity.CollabDecision;
import com.cc01cc.p.xihe.cp.workspace.service.DecisionService;
import com.cc01cc.p.xihe.cp.workspace.service.DecisionService.CreateCommand;
import com.cc01cc.p.xihe.cp.workspace.service.DecisionService.DecisionView;
import com.cc01cc.p.xihe.cp.workspace.service.DecisionService.RefView;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * task-1652: workspace decision API.
 *
 * <p>Create is always `proposed`; effective/voided are separate human-only commands. The reverse
 * ref and export faces use the same visibility predicate as the list, so a private decision cannot
 * become an existence oracle through a guessed ref.</p>
 */
@RestController
@RequestMapping("/api/v1/workspaces/{workspaceId}/decisions")
public class DecisionController {

    private final DecisionService service;

    public DecisionController(DecisionService service) {
        this.service = service;
    }

    @GetMapping
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:read")
    public List<DecisionView> list(@PathVariable UUID workspaceId,
                                   @RequestParam(value = "screen", required = false) String screen) {
        return service.list(actor(), workspaceId, screen);
    }

    @PostMapping
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:WRITE_WORKSPACE_CONTENT")
    public ResponseEntity<DecisionView> create(@PathVariable UUID workspaceId,
                                               @RequestBody CreateRequest request) {
        if (request == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "Request body is required");
        }
        List<RefView> refs = request.refs() == null ? List.of() : request.refs().stream()
                .map(ref -> ref == null ? null : new RefView(ref.type(), ref.id()))
                .toList();
        DecisionView view = service.create(actor(), CollabDecision.ACTOR_HUMAN, workspaceId,
                new CreateCommand(request.projectKey(), request.title(), request.summary(),
                        request.visibility(), request.replaces(), request.revisitWhen(),
                        request.deferUntil(), refs, request.evidence(),
                        request.optionsConsidered()));
        return ResponseEntity.status(HttpStatus.CREATED).body(view);
    }

    @GetMapping("/{decisionId}")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:read")
    public DecisionView get(@PathVariable UUID workspaceId, @PathVariable UUID decisionId) {
        return service.get(actor(), workspaceId, decisionId);
    }

    @PostMapping("/{decisionId}/effective")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:MANAGE_WORKSPACE_POLICY")
    public DecisionView effective(@PathVariable UUID workspaceId, @PathVariable UUID decisionId) {
        return service.effective(actor(), CollabDecision.ACTOR_HUMAN, workspaceId, decisionId);
    }

    @PostMapping("/{decisionId}/voided")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:MANAGE_WORKSPACE_POLICY")
    public DecisionView voided(@PathVariable UUID workspaceId, @PathVariable UUID decisionId,
                               @RequestBody(required = false) VoidRequest request) {
        return service.voided(actor(), CollabDecision.ACTOR_HUMAN, workspaceId, decisionId,
                request == null ? null : request.reason());
    }

    @GetMapping("/by-ref")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:read")
    public List<DecisionView> byRef(@PathVariable UUID workspaceId,
                                    @RequestParam("type") String type,
                                    @RequestParam("refId") String refId) {
        return service.byRef(actor(), workspaceId, type, refId);
    }

    @GetMapping(value = "/export", produces = MediaType.APPLICATION_JSON_VALUE)
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:read")
    public ResponseEntity<String> export(@PathVariable UUID workspaceId) {
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .body(service.export(actor(), workspaceId));
    }

    private static UUID actor() {
        String userId = TenantContext.getUserId();
        if (userId == null || userId.isBlank()) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED",
                    "Authentication required");
        }
        try {
            return UUID.fromString(userId);
        } catch (IllegalArgumentException failure) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED",
                    "Authentication required");
        }
    }

    public record CreateRequest(String projectKey, String title, String summary, String visibility,
                                List<String> replaces, Instant revisitWhen, Instant deferUntil,
                                List<RefRequest> refs, List<String> evidence,
                                List<String> optionsConsidered) {
    }

    public record RefRequest(String type, String id) {
    }

    public record VoidRequest(String reason) {
    }
}
