package com.cc01cc.p.xihe.cp.chat.service;

import com.cc01cc.p.xihe.cp.chat.entity.SessionForkRequest;
import com.cc01cc.p.xihe.cp.chat.repository.SessionForkRequestRepository;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class SessionForkRecoveryWriter {
    private final SessionForkRequestRepository forkRequests;
    public SessionForkRecoveryWriter(SessionForkRequestRepository forkRequests) {
        this.forkRequests = forkRequests;
    }
    @Transactional
    public List<SessionForkRequest> lockRecoverableRows(Instant copyingBefore, Instant cleanupBefore, int batchSize) {
        return forkRequests.lockRecoverableRows(copyingBefore, cleanupBefore, batchSize);
    }
    @Transactional
    public Optional<SessionForkRequest> findByChildSessionIdForUpdate(UUID childSessionId) {
        return forkRequests.findByChildSessionIdForUpdate(childSessionId);
    }
    @Transactional
    public void save(SessionForkRequest request) {
        forkRequests.save(request);
    }
}
