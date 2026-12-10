package com.cc01cc.p.xihe.cp.oauth;

import java.util.Map;
import org.springframework.security.access.prepost.PreAuthorize;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.policy.CapabilityAuthorities;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;

@RestController
public class OAuthController {

    private static final Logger logger = LoggerFactory.getLogger(OAuthController.class);

    private final OAuthCredentialService service;
    private final WorkspaceService workspaceService;

    public OAuthController(OAuthCredentialService service, WorkspaceService workspaceService) {
        this.service = service;
        this.workspaceService = workspaceService;
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/api/v1/oauth/sessions")
    public ResponseEntity<?> start(Authentication authentication, @RequestBody StartRequest request) {
        try {
            String userId = requireAuthentication(authentication);
            String workspaceId = required(request.workspaceId(), "workspaceId");
            // PLAN-0470 #20: workspace access is an orchestration-entry gate;
            // the credential service no longer reads Workspace data.
            workspaceService.requireOwnerOrMemberAccess(workspaceId, userId);
            OAuthCredentialService.AuthorizationStart start = service.start(new OAuthCredentialService.StartRequest(
                    userId,
                    workspaceId,
                    required(request.serverId(), "serverId"),
                    required(request.remoteEndpoint(), "remoteEndpoint"),
                    required(request.clientId(), "clientId"),
                    required(request.authorizationEndpoint(), "authorizationEndpoint"),
                    required(request.tokenEndpoint(), "tokenEndpoint"),
                    required(request.redirectUri(), "redirectUri"),
                    required(request.scope(), "scope")));
            return ResponseEntity.ok(Map.of(
                    "state", start.state(),
                    "codeChallenge", start.codeChallenge(),
                    "authorizationUrl", start.authorizationUrl(),
                    "expiresAtMillis", start.expiresAtMillis()));
        } catch (IllegalArgumentException e) {
            logger.warn("OAuth session start rejected: {}", e.getMessage());
            return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "OAuth session request is invalid");
        }
    }

    @GetMapping("/api/v1/oauth/callback")
    public ResponseEntity<?> callback(@RequestParam String state, @RequestParam String code) {
        try {
            service.complete(state, code);
            return ResponseEntity.ok(Map.of("status", "authorized"));
        } catch (IllegalArgumentException e) {
            logger.warn("OAuth callback rejected: {}", e.getMessage());
            return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "OAuth callback is invalid");
        }
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/api/v1/oauth/revoke")
    public ResponseEntity<?> revoke(Authentication authentication, @RequestBody BindingRequest request) {
        try {
            String userId = requireAuthentication(authentication);
            String workspaceId = required(request.workspaceId(), "workspaceId");
            // PLAN-0470 #20: same entry-level gate as start/token.
            workspaceService.requireOwnerOrMemberAccess(workspaceId, userId);
            boolean revoked = service.revoke(userId, workspaceId, required(request.serverId(), "serverId"));
            if (!revoked) {
                return ProblemDetailsHandler.problemResponse(HttpStatus.NOT_FOUND, "OAUTH_CREDENTIAL_NOT_FOUND", "OAuth credential not found");
            }
            return ResponseEntity.ok(Map.of("status", "revoked"));
        } catch (IllegalArgumentException e) {
            logger.warn("OAuth revoke rejected: {}", e.getMessage());
            return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "OAuth revoke request is invalid");
        }
    }

    @PostMapping("/internal/v1/oauth/token")
    public ResponseEntity<?> token(Authentication authentication, @RequestBody BindingRequest request) {
        if (authentication == null || !authentication.isAuthenticated()
                || !CapabilityAuthorities.hasCapability(authentication,
                        CapabilityAuthorities.CAP_INTERNAL_SERVICE)) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.FORBIDDEN, "FORBIDDEN", "Internal service authorization required");
        }
        // PLAN-0349: caller-side parameter problems are 400 (defensive branch, not a
        // cross-layer promise; Runtime maps its own 400s into the unavailable tier).
        if (isBlank(request.userId()) || isBlank(request.workspaceId())
                || isBlank(request.serverId()) || isBlank(request.scope())) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "OAuth token request is invalid");
        }
        try {
            // PLAN-0470 #20: the internal refresh entry verifies workspace
            // access up front (previously only the cache-miss path checked);
            // a member removed mid-TTL now fails here instead of serving a
            // cached token. IllegalArgumentException maps to the same 401
            // OAUTH_REAUTH_REQUIRED the wrapped broker failure produced.
            workspaceService.requireOwnerOrMemberAccess(request.workspaceId(), request.userId());
            OAuthCredentialService.AccessGrant grant = service.issueAccessToken(
                    request.userId(), request.workspaceId(), request.serverId(), request.scope());
            return ResponseEntity.ok(Map.of(
                    "access_token", grant.accessToken(),
                    "token_type", "Bearer",
                    "expires_in", grant.expiresIn(),
                    "scope", grant.scope()));
        } catch (OAuthBrokerException e) {
            if (e.kind() == OAuthBrokerException.Kind.REAUTH_REQUIRED) {
                logger.warn("OAuth token broker requires reauthorization: {}", e.getMessage());
                return ProblemDetailsHandler.problemResponse(
                        HttpStatus.UNAUTHORIZED, "OAUTH_REAUTH_REQUIRED", "OAuth reauthorization is required");
            }
            logger.warn("OAuth token broker temporarily unavailable: {}", e.getMessage());
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.SERVICE_UNAVAILABLE, "OAUTH_TOKEN_UNAVAILABLE", "OAuth token temporarily unavailable");
        } catch (IllegalArgumentException e) {
            logger.warn("OAuth token broker rejected: {}", e.getMessage());
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.UNAUTHORIZED, "OAUTH_REAUTH_REQUIRED", "OAuth reauthorization is required");
        }
    }

    private static String requireAuthentication(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()
                || authentication.getName() == null || authentication.getName().isBlank()) {
            throw new IllegalArgumentException("Not authenticated");
        }
        return authentication.getName();
    }

    private static String required(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    public record StartRequest(String workspaceId, String serverId, String remoteEndpoint, String clientId,
                               String authorizationEndpoint, String tokenEndpoint,
                               String redirectUri, String scope) {}

    public record BindingRequest(String userId, String workspaceId, String serverId, String scope) {}
}
