package com.cc01cc.p.xihe.cp.chat.service;

import com.cc01cc.p.xihe.cp.config.SessionConfigSnapshotService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.agent.SessionAllowedConfigService;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import tools.jackson.databind.JsonNode;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class SessionConfigWriteService {
    private final SessionRepository sessionRepository;
    private final SessionConfigSnapshotService snapshotService;
    private final SessionAllowedConfigService allowedConfigService;
    public SessionConfigWriteService(SessionRepository sessionRepository,
                                     SessionConfigSnapshotService snapshotService,
                                     SessionAllowedConfigService allowedConfigService) {
        this.sessionRepository = sessionRepository;
        this.snapshotService = snapshotService;
        this.allowedConfigService = allowedConfigService;
    }
    @Transactional
    public JsonNode apply(String sessionId, Map<String, String> changes, String actorId,
                          String expectedDigest) {
        Session session = sessionRepository.findById(parseUuid(sessionId))
                .filter(found -> !found.isArchived())
                .orElseThrow(SessionConfigWriteService::sessionNotFound);
        requireDigest(session, expectedDigest);
        if (session.getSpawnedFromSessionId() != null) {
            allowedConfigService.requireWithinAllowed(session.getId(), changes);
        }
        JsonNode updated = snapshotService.update(session.getId(), changes, actorId,
                parseUuid(session.getUserId()), parseOptionalUuid(session.getWorkspaceId()));
        session.setConfigSnapshot(updated);
        sessionRepository.save(session);
        return updated;
    }
    @Transactional
    public JsonNode reset(String sessionId, String key, String actorId, String expectedDigest) {
        Session session = sessionRepository.findById(parseUuid(sessionId))
                .filter(found -> !found.isArchived())
                .orElseThrow(SessionConfigWriteService::sessionNotFound);
        requireDigest(session, expectedDigest);
        JsonNode updated = snapshotService.reset(session.getId(), key, actorId,
                parseUuid(session.getUserId()), parseOptionalUuid(session.getWorkspaceId()));
        session.setConfigSnapshot(updated);
        sessionRepository.save(session);
        return updated;
    }
    private static void requireDigest(Session session, String expectedDigest) {
        String current = session.getConfigSnapshot() == null
                ? "" : session.getConfigSnapshot().path("digest").asText("");
        if (expectedDigest == null || expectedDigest.isBlank() || !expectedDigest.equals(current)) {
            throw new CpApiException(HttpStatus.CONFLICT, "SESSION_CONFIG_CONFLICT",
                    "The session configuration changed concurrently; re-read GET"
                            + " /api/v1/sessions/{sessionId}/config and retry with its digest");
        }
    }
    private static CpApiException sessionNotFound() {
        return new CpApiException(HttpStatus.NOT_FOUND, "SESSION_NOT_FOUND", "Session not found");
    }
    private static UUID parseUuid(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException malformed) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "sessionId must be a UUID");
        }
    }
    private static UUID parseOptionalUuid(String value) {
        return value == null || value.isBlank() ? null : UUID.fromString(value);
    }
}
