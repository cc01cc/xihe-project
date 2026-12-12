package com.cc01cc.p.xihe.cp.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.DataSeeder;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import java.util.LinkedHashMap;
import java.util.Map;

@RestController
    @RequestMapping("/api/v1/auth")
public class AuthController {
    private static final Logger logger = LoggerFactory.getLogger(AuthController.class);
    private final AuthService authService;
    private final WorkspaceService workspaceService;
    private final LoginAttemptService loginAttemptService;
    private final ClientIpResolver clientIpResolver;
    private final TransactionTemplate transactionTemplate;
    private final DataSeeder dataSeeder;
    private final RegistrationPolicy registrationPolicy;
    AuthController(AuthService authService, WorkspaceService workspaceService,
                   LoginAttemptService loginAttemptService,
                   ClientIpResolver clientIpResolver,
                   RegistrationPolicy registrationPolicy,
                   PlatformTransactionManager transactionManager) {
        this(authService, workspaceService, loginAttemptService, clientIpResolver,
                registrationPolicy, transactionManager, null);
    }
    @Autowired
    public AuthController(AuthService authService, WorkspaceService workspaceService,
                          LoginAttemptService loginAttemptService,
                          ClientIpResolver clientIpResolver,
                          RegistrationPolicy registrationPolicy,
                          PlatformTransactionManager transactionManager,
                          DataSeeder dataSeeder) {
        this.authService = authService;
        this.workspaceService = workspaceService;
        this.loginAttemptService = loginAttemptService;
        this.clientIpResolver = clientIpResolver;
        this.registrationPolicy = registrationPolicy;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.dataSeeder = dataSeeder;
    }
    @GetMapping("/bootstrap-status")
    public ResponseEntity<?> bootstrapStatus() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("initialized", authService.hasAnyUser());
        return ResponseEntity.ok(body);
    }
    @PostMapping("/register")
    public ResponseEntity<?> register(@Valid @RequestBody RegisterRequest request,
                                      HttpServletRequest httpRequest) {
        try {
            ClientIpResolver.ResolvedClientIp clientIp =
                    clientIpResolver.resolveClientIp(httpRequest);
            loginAttemptService.checkAndRecordRegister(clientIp.raw(), clientIp.bucketKey());
        } catch (LoginThrottledException e) {
            return rateLimited(e);
        }
        registrationPolicy.requireOpen();
        if (isBlank(request.getPassword())) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "password is required");
        }
        try {
            AuthResponse response = transactionTemplate.execute(status -> {
                User user = authService.registerUser(request);
                if (dataSeeder != null) {
                    dataSeeder.placeHumanInRootUnit(user);
                }
                return withFirstWorkspace(user);
            });
            return ResponseEntity.status(HttpStatus.CREATED).body(response);
        } catch (CpApiException e) {
            throw e;
        } catch (IllegalArgumentException e) {
            logger.warn("Registration failed: {}", e.getMessage());
            return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Registration failed");
        }
    }
    @PostMapping("/login")
    public ResponseEntity<?> login(@Valid @RequestBody LoginRequest request,
                                   HttpServletRequest httpRequest) {
        String ip = clientIpResolver.resolve(httpRequest);
        LoginAttemptService.Lease lease = null;
        try {
            lease = loginAttemptService.beginLogin(request.getIdentifier(), ip);
            if (!loginAttemptService.tryAcquireBcryptSlot()) {
                throw new LoginThrottledException(1);
            }
            try {
                User user = authService.authenticate(request);
                loginAttemptService.recordSuccess(lease);
                return ResponseEntity.ok(withFirstWorkspace(user));
            } finally {
                loginAttemptService.releaseBcryptSlot();
            }
        } catch (LoginThrottledException e) {
            return rateLimited(e);
        } catch (InvalidCredentialsException e) {
            loginAttemptService.recordCredentialFailure(lease);
            String identifier = request.getIdentifier();
            logger.warn("Login failed for {}: invalid credentials",
                    identifier != null && identifier.contains("@")
                            ? AuthLog.maskEmail(identifier) : identifier);
            return ProblemDetailsHandler.problemResponse(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_FAILED", "Invalid credentials");
        } catch (CpApiException e) {
            throw e;
        } finally {
            loginAttemptService.release(lease);
        }
    }
    @PostMapping("/refresh")
    public ResponseEntity<?> refresh(@Valid @RequestBody RefreshRequest request,
                                     @RequestHeader(value = "X-Workspace-Id", required = false) String workspaceHeader) {
        try {
            User user = authService.verifyRefresh(request.getRefreshToken());
            String workspaceId = workspaceHeader == null || workspaceHeader.isBlank()
                    ? firstWorkspaceId(user.getId().toString())
                    : workspaceService.requireContextWorkspace(
                            TenantContext.normalizeWorkspaceId(workspaceHeader), user.getId().toString());
            return ResponseEntity.ok(authService.issueTokens(user, workspaceId));
        } catch (CpApiException e) {
            throw e;
        } catch (IllegalArgumentException e) {
            logger.warn("Token refresh failed: {}", e.getMessage());
            return ProblemDetailsHandler.problemResponse(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_FAILED", "Invalid or expired refresh token");
        }
    }
    @GetMapping("/me")
    public ResponseEntity<?> me(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED", "Authorization required");
        }
        String userId = authentication.getName();
        UserResponse response = authService.getCurrentUser(userId);
        return ResponseEntity.ok(response);
    }
    private static ResponseEntity<Map<String, Object>> rateLimited(LoginThrottledException exception) {
        return ProblemDetailsHandler.problemResponse(HttpStatus.TOO_MANY_REQUESTS,
                "AUTH_RATE_LIMITED", "Too many login attempts; retry later",
                Map.of("Retry-After", Integer.toString(exception.getRetryAfterSeconds()),
                        "Cache-Control", "no-store"),
                null);
    }
    private AuthResponse withFirstWorkspace(User user) {
        return authService.issueTokens(user, firstWorkspaceId(user.getId().toString()));
    }
    private String firstWorkspaceId(String userId) {
        return workspaceService.firstActiveWorkspace(userId)
                .map(workspace -> workspace.getId().toString())
                .orElse(null);
    }
    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
