package com.cc01cc.p.xihe.cp.instance;

import com.cc01cc.p.xihe.cp.auth.ClientIpResolver;
import org.springframework.security.access.prepost.PreAuthorize;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.auth.service.InstanceOwnershipService;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/instance")
public class InstanceOwnerController {
    public record OwnerView(String ownerUserId, String assignedAt, boolean isCurrentUser) {}
    public record TransferRequest(String targetUserId, String password, String reason) {}
    private final InstanceOwnershipService ownership;
    private final ClientIpResolver clientIpResolver;
    public InstanceOwnerController(InstanceOwnershipService ownership,
                                   ClientIpResolver clientIpResolver) {
        this.ownership = ownership;
        this.clientIpResolver = clientIpResolver;
    }
    @PreAuthorize("isAuthenticated()")
    @GetMapping("/owner")
    public ResponseEntity<OwnerView> get() {
        return ResponseEntity.ok(view(ownership.current(), callerId()));
    }
    @PutMapping("/owner")
    public ResponseEntity<OwnerView> transfer(@RequestBody(required = false) TransferRequest request,
                                              HttpServletRequest httpRequest) {
        if (request == null || isBlank(request.targetUserId()) || isBlank(request.password())) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "targetUserId and password are required");
        }
        if (request.reason() != null && request.reason().length() > 200) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "reason must be at most 200 characters");
        }
        UUID targetUserId;
        try {
            targetUserId = UUID.fromString(request.targetUserId().trim());
        } catch (IllegalArgumentException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "targetUserId must be a UUID", e);
        }
        InstanceOwnershipService.OwnerState state = ownership.transfer(
                callerId(), targetUserId, request.password(), clientIpResolver.resolve(httpRequest),
                request.reason());
        return ResponseEntity.ok(view(state, callerId()));
    }
    private static OwnerView view(InstanceOwnershipService.OwnerState state, String callerId) {
        return new OwnerView(
                state.ownerUserId() == null ? null : state.ownerUserId().toString(),
                state.assignedAt() == null ? null : state.assignedAt().toString(),
                state.belongsTo(callerId));
    }
    static String callerId() {
        String userId = TenantContext.getUserId();
        if (userId == null || userId.isBlank()) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED",
                    "Authorization required");
        }
        return userId;
    }
    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
    static String isoOrNull(Instant instant) {
        return instant == null ? null : instant.toString();
    }
}
