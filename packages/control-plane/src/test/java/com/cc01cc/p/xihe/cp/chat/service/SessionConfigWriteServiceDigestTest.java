package com.cc01cc.p.xihe.cp.chat.service;


import com.cc01cc.p.xihe.cp.agent.SessionAllowedConfigService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.SessionConfigSnapshotService;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * task-1859: a session-config PATCH must carry the current digest, and a stale one is a 409.
 *
 * <p>This is a plain unit test: the conflict happens before any desired-row write, so no
 * transaction or database is needed to prove the lost-update guard.</p>
 */
class SessionConfigWriteServiceDigestTest {

    private final SessionRepository sessions = mock(SessionRepository.class);
    private final SessionConfigSnapshotService snapshots = mock(SessionConfigSnapshotService.class);
    private final SessionAllowedConfigService allowed = mock(SessionAllowedConfigService.class);
    private final ObjectMapper json = new ObjectMapper();
    private final SessionConfigWriteService service =
            new SessionConfigWriteService(sessions, snapshots, allowed);

    @Test
    void staleDigestIsAConflictBeforeAnyDesiredWrite() {
        UUID sessionId = UUID.randomUUID();
        when(sessions.findById(sessionId)).thenReturn(Optional.of(session(sessionId, "current")));
        CpApiException refused = assertThrows(CpApiException.class,
                () -> service.apply(sessionId.toString(), Map.of(
                        "agent-config.runMaxTurns", "25"), "actor", "stale"));
        assertEquals(409, refused.getStatus().value());
        assertEquals("SESSION_CONFIG_CONFLICT", refused.getCode());
    }

    @Test
    void matchingDigestDelegatesAndPersistsTheNewSnapshot() {
        UUID sessionId = UUID.randomUUID();
        Session session = session(sessionId, "current");
        when(sessions.findById(sessionId)).thenReturn(Optional.of(session));
        when(snapshots.update(sessionId, Map.of("agent-config.runMaxTurns", "25"), "actor",
                UUID.fromString(session.getUserId()), null))
                .thenReturn(json.createObjectNode().put("digest", "next"));
        service.apply(sessionId.toString(), Map.of(
                "agent-config.runMaxTurns", "25"), "actor", "current");
        assertEquals("next", session.getConfigSnapshot().path("digest").asText());
    }

    @Test
    void resetUsesTheSameDigestGuardAndPersistsTheInheritedSnapshot() {
        UUID sessionId = UUID.randomUUID();
        Session session = session(sessionId, "current");
        when(sessions.findById(sessionId)).thenReturn(Optional.of(session));
        when(snapshots.reset(sessionId, "agent-config.runMaxTurns", "actor",
                UUID.fromString(session.getUserId()), null))
                .thenReturn(json.createObjectNode().put("digest", "inherited"));
        service.reset(sessionId.toString(), "agent-config.runMaxTurns", "actor", "current");
        assertEquals("inherited", session.getConfigSnapshot().path("digest").asText());
    }

    @Test
    void resetWithAStaleDigestIsTheSameConflictBeforeAnyRowIsDeleted() {
        UUID sessionId = UUID.randomUUID();
        when(sessions.findById(sessionId)).thenReturn(Optional.of(session(sessionId, "current")));
        CpApiException refused = assertThrows(CpApiException.class,
                () -> service.reset(sessionId.toString(), "agent-config.runMaxTurns", "actor", "stale"));
        assertEquals(409, refused.getStatus().value());
        assertEquals("SESSION_CONFIG_CONFLICT", refused.getCode());
    }

    private Session session(UUID id, String digest) {
        Session session = new Session(null, UUID.randomUUID().toString(), "digest test");
        session.setId(id);
        session.setConfigSnapshot(json.createObjectNode().put("digest", digest));
        return session;
    }
}
