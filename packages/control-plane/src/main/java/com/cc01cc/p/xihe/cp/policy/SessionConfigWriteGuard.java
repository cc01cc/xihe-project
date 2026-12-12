package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.service.SessionReadAccess;

import java.util.Set;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Who may rewrite one session's frozen configuration snapshot.
 *
 * <p>One rule, one atom, no role-name branch:</p>
 *
 * <ul>
 *   <li><b>The session's creator needs no atom.</b> {@code role=OWNER} on the participant row is
 *       the owner predicate; the write face first asks {@link SessionReadAccess}
 *       and, when the caller owns the session, proceeds. Introducing a second "owner switch"
 *       would let the two disagree.</li>
 *   <li><b>Everyone else needs {@code MANAGE_SESSION_CONFIG} in the addressed scope</b> — the
 *       workspace roles WS_OWNER / WS_EDITOR and the instance administrator hold it by default
 *       workspace roles WS_OWNER / WS_EDITOR and the instance administrator hold it by default.
 *       It is a plain action atom (permission-catalog rule), never a capability alias.</li>
 *
 * <p>The read face has its own, wider predicate ({@link SessionReadAccess#requireReadable}): an
 * invited HUMAN participant may read the snapshot but may not write it. That asymmetry is
 * deliberate — reading a frozen document does not change what a run will consume.</p>
 *
 * <p>Every decision writes one durable audit row under {@link #AUDIT_ACTION} carrying the actor,
 * the session, {@code allowed}/{@code denied} and, on an atom hit, the grant source(s) that carried
 * the atom. That is the "atom → grant provenance" trail the project requires for a new permission
 * face; a bare 403 without it would leave "who changed this" unanswerable.</p>
 */
@Component
public class SessionConfigWriteGuard {

    /** Durable audit action of one session-config write decision (allowed or refused). */
    public static final String AUDIT_ACTION = "session.config.updated";

    /** Tool dimension of the same audit record. */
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

    /**
     * Authorizes one snapshot write. The authorized row is deliberately <b>not</b> returned: it is
     * loaded in a read-only transaction, so the write must re-read it inside its own transaction
     * ({@code SessionConfigWriteService}). Returning the entity would invite a detached merge that
     * silently overwrites a concurrent write.
     *
     * @throws CpApiException 404 when the session is not addressable by this actor in this
     *         workspace (the historical session-read shape), 403 when the session is readable but
     *         the caller neither owns it nor holds the atom.
     */
    public void require(String actorId, String workspaceId, String sessionId) {
        // requireResolvedReadable keeps the workspace gate (404/409) the read face applies; resolving
        // here would skip it and let a caller address a session in a workspace they cannot reach.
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

    /**
     * A refused write for a caller who <b>could</b> read the session: log the canonical deny line
     * and the durable row so the refusal is attributable to an atom, not to a guess.
     */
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
