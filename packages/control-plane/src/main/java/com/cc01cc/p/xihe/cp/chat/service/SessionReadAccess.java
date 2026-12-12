package com.cc01cc.p.xihe.cp.chat.service;

import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.policy.GrantAuthorizationService;
import com.cc01cc.p.xihe.cp.policy.PolicyRequest;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.policy.ToolShape;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.List;
import java.util.UUID;

@Service
public class SessionReadAccess {
    public record AccessDecision(boolean owner, boolean invitedHuman, boolean manager) {
        public boolean readAllowed() {
            return owner || invitedHuman;
        }
        public boolean rosterAllowed() {
            return owner || invitedHuman || manager;
        }
    }
    public record Resolved(Session session, AccessDecision access) {
    }
    private final SessionRepository sessionRepository;
    private final SessionParticipantRepository participantRepository;
    private final WorkspaceService workspaceService;
    private final GrantAuthorizationService grantAuthorizationService;
    public SessionReadAccess(SessionRepository sessionRepository,
                             SessionParticipantRepository participantRepository,
                             WorkspaceService workspaceService,
                             GrantAuthorizationService grantAuthorizationService) {
        this.sessionRepository = sessionRepository;
        this.participantRepository = participantRepository;
        this.workspaceService = workspaceService;
        this.grantAuthorizationService = grantAuthorizationService;
    }
    @Transactional(readOnly = true)
    public Resolved resolve(String actorId, String workspaceId, String sessionId) {
        Session session = sessionRepository.findById(parseUuid(sessionId))
                .filter(found -> !found.isArchived())
                .orElseThrow(SessionReadAccess::sessionNotFound);
        boolean workspaceless = session.getWorkspaceId() == null;
        if (!workspaceless) {
            if (workspaceId == null || workspaceId.isBlank()) {
                throw CpApiException.workspaceContextRequired();
            }
            if (!workspaceId.equals(session.getWorkspaceId())) {
                throw sessionNotFound();
            }
        }
        UUID actorUuid = actorUuid(actorId);
        boolean owner = actorUuid != null && session.getUserId() != null
                && actorUuid.toString().equals(session.getUserId());
        boolean invitedHuman = !owner && actorUuid != null && participantRepository
                .existsBySessionIdAndPrincipalKindAndPrincipalIdAndDisabledAtIsNull(
                        session.getId(), SessionParticipant.KIND_HUMAN, actorUuid);
        boolean manager = !owner && !invitedHuman && !workspaceless
                && canManage(actorId, workspaceId, session);
        return new Resolved(session, new AccessDecision(owner, invitedHuman, manager));
    }
    public Session requireOwned(String actorId, String workspaceId, String sessionId) {
        Resolved resolved = resolve(actorId, workspaceId, sessionId);
        requireWorkspaceFor(actorId, workspaceId, resolved.session());
        if (!resolved.access().owner()) {
            throw sessionNotFound();
        }
        return resolved.session();
    }
    public Session requireReadable(String actorId, String workspaceId, String sessionId) {
        Resolved resolved = resolve(actorId, workspaceId, sessionId);
        requireWorkspaceFor(actorId, workspaceId, resolved.session());
        if (!resolved.access().readAllowed()) {
            throw sessionNotFound();
        }
        return resolved.session();
    }
    public Resolved requireResolvedReadable(String actorId, String workspaceId, String sessionId) {
        Resolved resolved = resolve(actorId, workspaceId, sessionId);
        requireWorkspaceFor(actorId, workspaceId, resolved.session());
        if (!resolved.access().readAllowed()) {
            throw sessionNotFound();
        }
        return resolved;
    }
    public boolean canManage(String actorId, String workspaceId, Session session) {
        if (actorId == null) {
            return false;
        }
        if (actorId.equals(session.getUserId())) {
            return true;
        }
        boolean instanceAdministrator = grantAuthorizationService.allowsUserOnly(new PolicyRequest(
                "manage_session_participants_instance",
                List.of(ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_MEMBERS), List.of("*"),
                ToolShape.OPAQUE, actorId, null, session.getId().toString(), null, null));
        if (instanceAdministrator) {
            return true;
        }
        if (workspaceId == null || workspaceId.isBlank()) {
            return false;
        }
        if (!workspaceService.isWorkspaceMember(workspaceId, actorId)) {
            return false;
        }
        PolicyRequest request = new PolicyRequest("manage_session_participants",
                List.of(ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_AGENTS), List.of("*"),
                ToolShape.OPAQUE, actorId, workspaceId, session.getId().toString(), null, null);
        return grantAuthorizationService.allowsUserOnly(request);
    }
    private void requireWorkspaceFor(String actorId, String workspaceId, Session session) {
        if (session.getWorkspaceId() == null) {
            return;
        }
        requireWorkspace(actorId, workspaceId);
    }
    private void requireWorkspace(String actorId, String workspaceId) {
        if (actorId == null || actorId.isBlank() || workspaceId == null || workspaceId.isBlank()) {
            throw CpApiException.workspaceContextRequired();
        }
        workspaceService.requireAccessibleWorkspace(workspaceId, actorId);
    }
    private static UUID actorUuid(String actorId) {
        if (actorId == null || actorId.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(actorId);
        } catch (IllegalArgumentException notUuid) {
            return null;
        }
    }
    private static UUID parseUuid(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "sessionId must be a UUID");
        }
        try {
            return UUID.fromString(sessionId);
        } catch (IllegalArgumentException invalidSessionId) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "sessionId must be a UUID");
        }
    }
    private static CpApiException sessionNotFound() {
        return new CpApiException(HttpStatus.NOT_FOUND, "SESSION_NOT_FOUND", "Session not found");
    }
}
