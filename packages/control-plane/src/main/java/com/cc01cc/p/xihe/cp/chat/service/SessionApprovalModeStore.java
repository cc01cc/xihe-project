package com.cc01cc.p.xihe.cp.chat.service;

import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class SessionApprovalModeStore {
    private final SessionRepository sessionRepository;
    public SessionApprovalModeStore(SessionRepository sessionRepository) {
        this.sessionRepository = sessionRepository;
    }
    @Transactional(readOnly = true)
    public Optional<String> findApprovalMode(UUID sessionId) {
        return sessionRepository.findById(sessionId).map(Session::getApprovalMode);
    }
    @Transactional
    public void setApprovalMode(UUID sessionId, String mode) {
        Session session = sessionRepository.findById(sessionId)
                .orElseThrow(() -> new IllegalStateException("session not found: " + sessionId));
        session.setApprovalMode(mode);
        sessionRepository.save(session);
    }
}
