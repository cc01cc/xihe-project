package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.TenantContext;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class SteerController {
    private final SteerService steers;
    public SteerController(SteerService steers) {
        this.steers = steers;
    }
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/api/v1/sessions/{childSessionId}/steers")
    public ResponseEntity<FollowUpQueueSnapshot> steer(
            @PathVariable String childSessionId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) SteerService.SteerRequest request) {
        SteerService.SteerResult result = steers.steer(
                childSessionId, TenantContext.getUserId(), TenantContext.getWorkspaceId(),
                idempotencyKey == null ? null : idempotencyKey.trim(), request);
        return ResponseEntity.status(result.replayed() ? HttpStatus.OK : HttpStatus.ACCEPTED)
                .body(result.snapshot());
    }
}
