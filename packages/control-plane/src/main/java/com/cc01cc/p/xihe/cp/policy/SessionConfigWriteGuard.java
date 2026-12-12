package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.service.SessionReadAccess;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
public class SessionConfigWriteGuard {
    public static final String AUDIT_ACTION = "session.config.updated";
    public static final String AUDIT_TOOL = "session_config_manage";
    private final SessionReadAccess sessionReadAccess;
    private final RequesterAuthority requesterAuthority;
    private final AuditLogger auditLogger;
    public SessionConfigWriteGuard(SessionReadAccess sessionReadAccess,
                                   RequesterAuthority requesterAuthority,
                                   AuditLogger auditLogger) {
        this.sessionReadAccess = sessionReadAccess;
        this.requesterAuthority = requesterAuthority;
        this.auditLogger = auditLogger;
    }
    public void require(String actorId, String workspaceId, String sessionId) {
        SessionReadAccess.Resolved resolved =
                sessionReadAccess.requireResolvedReadable(actorId, workspaceId, sessionId);
        if (resolved.access().owner()) {
            return;
        }
        UUID subjectId = parseUuid(actorId);
        UUID scope = parseUuid(workspaceId);
        if (subjectId == null
                || !requesterAuthority.holdsActionAtom(subjectId,
                        ToolFaceRegistry.ACTION_MANAGE_SESSION_CONFIG, scope)) {
            logDenied(actorId, workspaceId, sessionId, Set.of());
            throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "The session owner or MANAGE_SESSION_CONFIG is required to change this"
                            + " session's configuration");
        }
        Set<String> sources = requesterAuthority.atomSources(subjectId,
                ToolFaceRegistry.ACTION_MANAGE_SESSION_CONFIG, scope);
        audit(actorId, workspaceId, sessionId, "allowed", sources);
    }
    private void logDenied(String actorId, String workspaceId, String sessionId, Set<String> sources) {
        UUID subjectId = parseUuid(actorId);
        requesterAuthority.logActionAtomDenied(ToolFaceRegistry.ACTION_MANAGE_SESSION_CONFIG,
                subjectId, parseUuid(workspaceId));
        audit(actorId, workspaceId, sessionId, "denied", sources);
    }
    private void audit(String actorId, String workspaceId, String sessionId, String result,
                       Set<String> sources) {
        String detail = "result=" + result
                + " actor=" + actorId
                + " sessionId=" + sessionId
                + " atom=" + ToolFaceRegistry.ACTION_MANAGE_SESSION_CONFIG
                + " atomSources=" + (sources.isEmpty() ? "-" : String.join(",", sources));
        auditLogger.record(sessionId, AUDIT_TOOL, AUDIT_ACTION, detail, workspaceId, actorId);
    }
    private static UUID parseUuid(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException notUuid) {
            return null;
        }
    }
}
