package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.chat.service.SessionService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Policy administration API: tool faces and the explicit session approval-mode override.
 *
 * <p>Route: `/api/v1/policy/**`. All endpoints require USER or ADMIN; instance-layer writes and
 * `locked` flags additionally require ADMIN (decisions #53/#56/#58).</p>
 */
@RestController
@RequestMapping("/api/v1/policy")
public class PolicyController {

    private final PolicyRuleService ruleService;
    private final ToolFaceService faceService;
    private final SessionPolicyState sessionState;
    private final SessionApprovalMode sessionApprovalMode;
    private final SessionService sessionService;
    private final RequesterAuthority requesterAuthority;

    public PolicyController(PolicyRuleService ruleService, ToolFaceService faceService,
                            SessionPolicyState sessionState, SessionApprovalMode sessionApprovalMode,
                            SessionService sessionService, RequesterAuthority requesterAuthority) {
        this.ruleService = ruleService;
        this.faceService = faceService;
        this.sessionState = sessionState;
        this.sessionApprovalMode = sessionApprovalMode;
        this.sessionService = sessionService;
        this.requesterAuthority = requesterAuthority;
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/domains")
    public ResponseEntity<?> domains() {
        String userId = TenantContext.getUserId();
        String workspaceId = TenantContext.getWorkspaceId();
        return ResponseEntity.ok(ruleService.domains(userId, workspaceId));
    }

    // The /policy/rules CRUD routes are gone with the rule
    // adjudication engine — authorization is the grant lookup and the approval trigger is the
    // approval-policy ask list. No permission-rules UI page consumes them.

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/tool-faces")
    public ResponseEntity<?> listFaces(@RequestParam String scope) {
        try {
            return ResponseEntity.ok(faceService.list(scope, TenantContext.getUserId(),
                    TenantContext.getWorkspaceId(), isAdmin()));
        } catch (CpApiException e) {
            return problem(e);
        }
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/tool-faces")
    public ResponseEntity<?> upsertFace(@RequestBody Map<String, Object> body) {
        String scope = body == null ? null : String.valueOf(body.get("scope"));
        try {
            return ResponseEntity.ok(faceService.upsert(scope, TenantContext.getUserId(),
                    TenantContext.getWorkspaceId(), isAdmin(),
                    new ToolFaceService.FaceInput(asString(body, "tool"), asString(body, "actionClass"),
                            asString(body, "shape"))));
        } catch (CpApiException e) {
            return problem(e);
        }
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/mode")
    public ResponseEntity<?> getMode(@RequestParam String sessionId) {
        String userId = TenantContext.getUserId();
        String workspaceId = TenantContext.getWorkspaceId();
        if (userId == null || workspaceId == null) {
            return ProblemDetailsHandler.workspaceContextRequired();
        }
        try {
            // GET /policy/mode is the UI's read of the session approval mode + rule
            // count — a session read face (owner or invited enabled HUMAN). The POST below keeps
            // requireCurrent (owner-only): a read widening must never widen this write face.
            sessionService.requireReadable(sessionId, userId, workspaceId);
        } catch (CpApiException e) {
            return problem(e);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        SessionPolicyState.Entry snapshot = sessionState.snapshot(sessionId).orElse(null);
        payload.put("sessionId", sessionId);
        payload.put("mode", sessionApprovalMode.modeOf(sessionId)
                .orElse(LayeredPolicyResolver.MODE_MANUAL));
        payload.put("sessionRules", snapshot == null ? 0 : snapshot.rules().size());
        return ResponseEntity.ok(payload);
    }

    /**
     * Session-scoped approval-mode switch.
     *
     * <p>No permission-tier guard authorizes this write. Approval mode is a plain session safety
     * override: the session owner writes it, and no member permission atom or {@code view/workspace/full}
     * member permission atom or {@code view/workspace/full} value participates.</p>
     */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/mode")
    public ResponseEntity<?> setMode(@RequestBody Map<String, Object> body) {
        String sessionId = asString(body, "sessionId");
        String mode = asString(body, "mode");
        if (sessionId == null || mode == null) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "sessionId and mode are required");
        }
        String userId = TenantContext.getUserId();
        String workspaceId = TenantContext.getWorkspaceId();
        if (userId == null || userId.isBlank() || workspaceId == null || workspaceId.isBlank()) {
            // Missing workspace context is a conflict with the account state (409).
            return problem(CpApiException.workspaceContextRequired());
        }
        try {
            sessionService.requireCurrent(sessionId, userId, workspaceId);
        } catch (CpApiException e) {
            return problem(e);
        }
        if (!SessionPolicyState.MODES.contains(mode)) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "unsupported policy mode: " + mode);
        }
        try {
            sessionApprovalMode.setMode(sessionId, mode);
        } catch (IllegalArgumentException e) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    e.getMessage());
        } catch (IllegalStateException e) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.NOT_FOUND, "SESSION_NOT_FOUND",
                    e.getMessage());
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("sessionId", sessionId);
        payload.put("mode", mode);
        payload.put("scope", "session");
        return ResponseEntity.ok(payload);
    }

    /**
     * The workspace-policy face is gated by {@code MANAGE_WORKSPACE_POLICY}. Its
     * {@code scope_class=both} lets the same atom answer the instance face and the workspace face at
     * their own scope.
     *
     * <p>This predicate is the <b>instance</b> face, so the evaluation is instance-scope
     * ({@code workspaceId = null}): only instance rows participate. A workspace-scoped row is
     * deliberately invisible here — otherwise the workspace permission would leak into the instance
     * face (pinned by {@code ToolFaceAdminAtomScopeIntegrationTest}).</p>
     *
     * <p>The role-administration atom is deliberately not used: it is shared with
     * {@code /api/v1/presets} and {@code /api/v1/bindings}, so granting it here would hand role
     * administration to ADMIN. Refusal shape (403 {@code FORBIDDEN} from the service) is the
     * contract.</p>
     */
    private boolean isAdmin() {
        return requesterAuthority.holdsActionAtom(ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_POLICY);
    }

    private static ResponseEntity<?> problem(CpApiException e) {
        return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
    }

    private static String asString(Map<String, Object> body, String key) {
        Object value = body == null ? null : body.get(key);
        return value == null ? null : String.valueOf(value);
    }
}


