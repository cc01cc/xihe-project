package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.service.SessionService;
import com.cc01cc.p.xihe.cp.util.JacksonNodeExit;
import tools.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import java.util.UUID;

@RestController
public class RunProviderRequestFingerprintController {
    private final ChatRunReadService chatRunReadService;
    private final RunProviderRequestReadService providerRequestReadService;
    private final SessionService sessionService;
    public RunProviderRequestFingerprintController(ChatRunReadService chatRunReadService,
                                                   RunProviderRequestReadService providerRequestReadService,
                                                   SessionService sessionService) {
        this.chatRunReadService = chatRunReadService;
        this.providerRequestReadService = providerRequestReadService;
        this.sessionService = sessionService;
    }
    @PreAuthorize("isAuthenticated()")
    @GetMapping("/api/v1/chat/runs/{runId}/provider-request-fingerprint")
    public ResponseEntity<?> getFingerprint(@PathVariable String runId,
                                            @RequestParam(required = false) String against) {
        String userId = TenantContext.getUserId();
        String workspaceId = TenantContext.getWorkspaceId();
        if (userId == null || workspaceId == null) {
            return ProblemDetailsHandler.workspaceContextRequired();
        }
        try {
            ChatRun run = requireRun(runId, userId, workspaceId);
            ProviderRequestFingerprintReadService.View current = providerRequestReadService.viewFor(run);
            if (against == null || against.isBlank()) {
                return ResponseEntity.ok(
                        JacksonNodeExit.toDocument(ProviderRequestFingerprintReadService.envelope(current)));
            }
            ChatRun baseline = requireRun(against, userId, workspaceId);
            ProviderRequestFingerprintReadService.View baselineView = providerRequestReadService.viewFor(baseline);
            if (!baseline.getSessionId().equals(run.getSessionId())) {
                throw new CpApiException(HttpStatus.CONFLICT, "DIFF_SESSION_MISMATCH",
                        "Provider-request fingerprints from different sessions are not comparable");
            }
            ObjectNode diff = ProviderRequestFingerprintReadService.diff(baselineView, current);
            return ResponseEntity.ok(JacksonNodeExit.toDocument(diff));
        } catch (CpApiException exception) {
            return ProblemDetailsHandler.problemResponse(
                    exception.getStatus(), exception.getCode(), exception.getMessage());
        }
    }
    private ChatRun requireRun(String runId, String userId, String workspaceId) {
        UUID runUuid;
        try {
            runUuid = UUID.fromString(runId);
        } catch (IllegalArgumentException exception) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "RUN_NOT_FOUND", "Chat run not found");
        }
        ChatRun found = chatRunReadService.requireOwnedRun(runUuid, userId, workspaceId);
        sessionService.requireCurrent(found.getSessionId(), userId, workspaceId);
        return found;
    }
}
