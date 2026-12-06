package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
public class UserNotificationController {

    private final UserNotificationService service;

    public UserNotificationController(UserNotificationService service) {
        this.service = service;
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/api/v1/user-notifications/security-access")
    public ResponseEntity<UserNotificationService.Page> list(
            @RequestParam(value = "limit", required = false, defaultValue = "20") int limit,
            @RequestParam(value = "unreadOnly", required = false, defaultValue = "false")
            boolean unreadOnly,
            @RequestParam(value = "cursor", required = false) String cursor) {
        return ResponseEntity.ok(service.list(callerId(), limit, unreadOnly, cursor));
    }

    @PreAuthorize("isAuthenticated()")
    @PutMapping("/api/v1/user-notifications/security-access/{notificationId}/read")
    public ResponseEntity<Void> markRead(@PathVariable("notificationId") String rawNotificationId) {
        service.markRead(notificationId(rawNotificationId), callerId());
        return ResponseEntity.noContent().build();
    }

    private static UUID callerId() {
        String rawUserId = TenantContext.getUserId();
        try {
            return UUID.fromString(rawUserId);
        } catch (RuntimeException missingOrInvalidPrincipal) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED",
                    "Authentication required");
        }
    }

    private static UUID notificationId(String rawNotificationId) {
        try {
            return UUID.fromString(rawNotificationId);
        } catch (RuntimeException invalid) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "NOTIFICATION_NOT_FOUND",
                    "Notification not found");
        }
    }
}
