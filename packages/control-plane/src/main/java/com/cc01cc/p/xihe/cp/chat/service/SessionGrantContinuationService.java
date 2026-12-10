package com.cc01cc.p.xihe.cp.chat.service;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;

/** Inherits a continuation Run's authorization boundary from the Run it continues. */
@Component
public class SessionGrantContinuationService {

    private final ChatRunGrantRepository runGrants;

    public SessionGrantContinuationService(ChatRunGrantRepository runGrants) {
        this.runGrants = runGrants;
    }

    @Transactional
    public SessionGrantService.FrozenGrant inheritForRun(String runId, String sourceRunId) {
        UUID run = SessionGrantJson.requireUuid(runId, "runId");
        ChatRunGrantRow existing = runGrants.findById(run).orElse(null);
        if (existing != null) {
            return new SessionGrantService.FrozenGrant(existing.getSessionId().toString(),
                    existing.getRevision(), existing.getGrantDocument());
        }
        UUID source = SessionGrantJson.requireUuid(sourceRunId, "sourceRunId");
        ChatRunGrantRow parent = runGrants.findById(source)
                .orElseThrow(() -> new CpApiException(HttpStatus.CONFLICT, "SESSION_GRANT_NOT_FROZEN",
                        "The continuation source Run has no frozen Session grant"));
        ChatRunGrantRow frozen = new ChatRunGrantRow();
        frozen.setRunId(run);
        frozen.setSessionId(parent.getSessionId());
        frozen.setRevision(parent.getRevision());
        frozen.setGrantDocument(parent.getGrantDocument());
        frozen.setFrozenAt(Instant.now());
        runGrants.save(frozen);
        return new SessionGrantService.FrozenGrant(parent.getSessionId().toString(),
                parent.getRevision(), parent.getGrantDocument());
    }
}
