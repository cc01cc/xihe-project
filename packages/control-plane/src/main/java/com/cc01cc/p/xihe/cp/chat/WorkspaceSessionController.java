package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService;
import com.cc01cc.p.xihe.cp.chat.service.SessionService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import java.util.UUID;
@RestController
@RequestMapping("/api/v1/workspaces/{workspaceId}/sessions")
public class WorkspaceSessionController {
    private final SessionCreationService sessionCreationService;
    private final SessionParticipantService sessionParticipantService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private SessionService sessionService;
    public WorkspaceSessionController(SessionCreationService sessionCreationService,
                                      SessionParticipantService sessionParticipantService) {
        this.sessionCreationService = sessionCreationService;
        this.sessionParticipantService = sessionParticipantService;
    }
    @PostMapping
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<?> create(@PathVariable String workspaceId,
                                    @RequestBody(required = false) SessionRequests.CreateSessionRequest request,
                                    @RequestHeader(value = "X-Workspace-Id", required = false) String workspaceHeader) {
        try {
            Session session = sessionCreationService.create(TenantContext.getUserId(), workspaceId, workspaceHeader,
                    SessionRequests.paramsFrom(request));
            UUID primaryPrincipalId = sessionParticipantService.defaultToPrincipalIdFor(session.getId()).orElse(null);
            var effective = sessionService == null ? null
                    : sessionService.effectiveWorkingRoot(session).orElse(null);
            return ResponseEntity.status(HttpStatus.CREATED)
                    .body(SessionViews.toView(session, primaryPrincipalId,
                            effective == null ? null : effective.rootId(),
                            effective == null ? null : effective.source()));
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }
}
