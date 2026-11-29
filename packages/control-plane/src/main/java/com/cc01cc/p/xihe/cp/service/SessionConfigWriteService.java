package com.cc01cc.p.xihe.cp.service;

import com.cc01cc.p.xihe.cp.config.SessionConfigSnapshotService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.agent.SessionAllowedConfigService;
import com.cc01cc.p.xihe.cp.entity.Session;
import com.cc01cc.p.xihe.cp.repository.SessionRepository;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.Map;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * task-1541: the transactional write half of the session-config face.
 *
 * <p>It exists as its own bean for one reason: authorization happens <b>before</b> the write
 * transaction opens ({@code SessionConfigWriteGuard} is called by the controller), so the write
 * must not re-derive an owner predicate. Reusing {@code SessionService#updateConfigSnapshot}
 * would run {@code requireOwned} a second time — a second owner rule that only needs to disagree
 * once with the guard's (owner OR atom) to produce "the UI says I can edit, the API says 403".</p>
 *
 * <p>The row is re-read <b>inside</b> this transaction rather than handed in: the guard loaded it
 * in a read-only transaction, so a passed entity would arrive detached and its snapshot could
 * already have been replaced by a concurrent write. Reading by primary key makes the
 * read-modify-write a single transaction; a row that vanished or got archived in between answers the
 * same 404 the guard would have given, so nothing widens.</p>
 *
 * <p>The snapshot update goes through {@link SessionConfigSnapshotService#update} — the same
 * declaration-constraint path as creation — so an out-of-range value answers the readable 400
 * instead of being written.</p>
 */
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
    public JsonNode apply(String sessionId, Map<String, String> changes, String actorId) {
        Session session = sessionRepository.findById(parseUuid(sessionId))
                .filter(found -> !found.isArchived())
                .orElseThrow(SessionConfigWriteService::sessionNotFound);
        if (session.getSpawnedFromSessionId() != null) {
            allowedConfigService.requireWithinAllowed(session.getId(), changes);
        }
        JsonNode updated = snapshotService.update(session.getConfigSnapshot(), changes, actorId);
        session.setConfigSnapshot(updated);
        sessionRepository.save(session);
        return updated;
    }

    /** The guard already authorized this id; a row that disappeared still answers the same 404. */
    private static CpApiException sessionNotFound() {
        return new CpApiException(HttpStatus.NOT_FOUND, "SESSION_NOT_FOUND", "Session not found");
    }

    /**
     * The guard has already answered 400 INVALID_REQUEST for a malformed id (visibility follows
     * BL-294: legality first), so reaching here with an unparsable id is a programming error rather
     * than caller input — it is refused the same way, never passed to {@code findById(null)}.
     */
    private static UUID parseUuid(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException malformed) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "sessionId must be a UUID");
        }
    }
}
