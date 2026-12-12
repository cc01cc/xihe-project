package com.cc01cc.p.xihe.cp.context.service;

import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.policy.WorkspaceMembershipService;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
public class ContextAccessService {
    private final SessionRepository sessionRepository;
    private final WorkspaceMembershipService memberships;
    public ContextAccessService(SessionRepository sessionRepository,
                                WorkspaceMembershipService memberships) {
        this.sessionRepository = sessionRepository;
        this.memberships = memberships;
    }
    public boolean verifyAccess(String sessionId) {
        String userId = resolveUserId(sessionId);
        String workspaceId = resolveWorkspaceId(sessionId);
        if (userId == null || workspaceId == null) {
            return false;
        }
        return memberships.isMember(UUID.fromString(workspaceId), UUID.fromString(userId));
    }
    public String resolveUserId(String sessionId) {
        String tokenUserId = TenantContext.getUserId();
        if (tokenUserId != null) {
            return tokenUserId;
        }
        return sessionRepository.findById(UUID.fromString(sessionId)).map(s -> s.getUserId()).orElse(null);
    }
    public String resolveWorkspaceId(String sessionId) {
        String tokenWorkspaceId = TenantContext.getWorkspaceId();
        if (tokenWorkspaceId != null) {
            return tokenWorkspaceId;
        }
        return sessionRepository.findById(UUID.fromString(sessionId)).map(s -> s.getWorkspaceId()).orElse(null);
    }
    public HttpStatus checkPublicAccess(String userId, String workspaceId, String sessionId) {
        if (userId == null || workspaceId == null) {
            return HttpStatus.UNAUTHORIZED;
        }
        var session = sessionRepository.findById(UUID.fromString(sessionId)).orElse(null);
        if (session == null
                || !userId.equals(session.getUserId())
                || !workspaceId.equals(session.getWorkspaceId())) {
            return HttpStatus.NOT_FOUND;
        }
        return memberships.isMember(UUID.fromString(workspaceId), UUID.fromString(userId))
                ? HttpStatus.OK : HttpStatus.FORBIDDEN;
    }
}
