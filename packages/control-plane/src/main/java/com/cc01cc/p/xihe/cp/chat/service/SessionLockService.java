package com.cc01cc.p.xihe.cp.chat.service;

import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.Optional;
import java.util.UUID;

@Service
public class SessionLockService {
    private final SessionRepository sessionRepository;
    public SessionLockService(SessionRepository sessionRepository) {
        this.sessionRepository = sessionRepository;
    }
    public void lockRow(UUID sessionId) {
        sessionRepository.findByIdForUpdate(sessionId);
    }
    @Transactional
    public Optional<Session> lockAndFind(UUID sessionId) {
        return sessionRepository.findByIdForUpdate(sessionId);
    }
}
