package com.cc01cc.p.xihe.cp.chat.service;

import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class SessionAttachmentAnchorService {
    private static final Logger logger = LoggerFactory.getLogger(SessionAttachmentAnchorService.class);
    private final SessionRepository sessionRepository;
    @Autowired
    private com.cc01cc.p.xihe.cp.config.SessionConfigSnapshotService sessionConfigSnapshotService;
    private final SessionParticipantService sessionParticipantService;
    public SessionAttachmentAnchorService(SessionRepository sessionRepository,
                                          SessionParticipantService sessionParticipantService) {
        this.sessionRepository = sessionRepository;
        this.sessionParticipantService = sessionParticipantService;
    }
    @Transactional
    public void ensureExistsForAttachment(String sessionId, String workspaceId, String userId) {
        UUID id = UUID.fromString(sessionId);
        Optional<Session> existing = sessionRepository.findById(id);
        if (existing.isPresent()) {
            Session session = existing.get();
            if (session.isArchived()
                    || !workspaceId.equals(session.getWorkspaceId())
                    || !userId.equals(session.getUserId())) {
                throw new IllegalArgumentException("Session access denied");
            }
            return;
        }
        Session session = new Session(workspaceId, userId, "Attachment Upload");
        session.setId(id);
        session.setConfigSnapshot(sessionConfigSnapshotService.compute(userId, workspaceId));
        Session saved = sessionRepository.save(session);
        logger.info("Session created for attachments session={} workspace={}", sessionId, workspaceId);
    }
    @Transactional(readOnly = true)
    public Optional<Session> findExistingSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        return sessionRepository.findById(UUID.fromString(sessionId));
    }
    @Transactional(readOnly = true)
    public Session findOwnedSession(String sessionId, String workspaceId, String userId) {
        if (sessionId == null || sessionId.isBlank()) {
            return null;
        }
        return sessionRepository.findById(UUID.fromString(sessionId))
                .filter(session -> !session.isArchived())
                .filter(session -> workspaceId.equals(session.getWorkspaceId()))
                .filter(session -> userId.equals(session.getUserId()))
                .orElse(null);
    }
}
