package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.service.SessionReadAccess;
import com.cc01cc.p.xihe.cp.chat.service.SessionReadService;
import tools.jackson.databind.JsonNode;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Service
public class SessionTemporaryGrantService {
    public static final int DEFAULT_TTL_SECONDS = 900;
    public static final int MIN_TTL_SECONDS = 60;
    public static final int MAX_TTL_SECONDS = 8 * 60 * 60;
    public static final int MAX_ATOMS = 20;
    public static final String AUDIT_GRANTED = "session.temporary_grant.granted";
    public static final String AUDIT_REVOKED = "session.temporary_grant.revoked";
    static final String AUDIT_TOOL = "session_temporary_grant";
    private final SessionTemporaryGrantStore store;
    private final SessionReadAccess sessionReadAccess;
    private final SessionReadService sessionReadService;
    private final RequesterAuthority requesterAuthority;
    private final AuditLogger auditLogger;
    public SessionTemporaryGrantService(SessionTemporaryGrantStore store,
                                        SessionReadAccess sessionReadAccess,
                                        SessionReadService sessionReadService,
                                        RequesterAuthority requesterAuthority,
                                        AuditLogger auditLogger) {
        this.store = store;
        this.sessionReadAccess = sessionReadAccess;
        this.sessionReadService = sessionReadService;
        this.requesterAuthority = requesterAuthority;
        this.auditLogger = auditLogger;
    }
    @Transactional
    public SessionTemporaryGrant issue(String actorId, String workspaceId, String sessionId,
                                       JsonNode rawAtoms, Integer ttlSeconds) {
        SessionReadAccess.Resolved resolved =
                sessionReadAccess.resolve(actorId, workspaceId, sessionId);
        if (!resolved.access().readAllowed()) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "SESSION_NOT_FOUND", "Session not found");
        }
        if (!resolved.access().owner()) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "only the session creator may issue a temporary grant");
        }
        UUID actorUuid = parseUuid(actorId);
        UUID workspaceUuid = parseUuid(workspaceId);
        if (actorUuid == null || workspaceUuid == null) {
            throw new CpApiException(HttpStatus.CONFLICT, "WORKSPACE_CONTEXT_REQUIRED",
                    "a workspace context is required to issue a temporary grant");
        }
        if (!requesterAuthority.holdsActionAtom(actorUuid,
                ToolFaceRegistry.ACTION_SESSION_PERMISSION_CONFIGURE, workspaceUuid)) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    ToolFaceRegistry.ACTION_SESSION_PERMISSION_CONFIGURE
                            + " is required to issue a temporary grant");
        }
        List<GrantIntersectionEvaluator.PermissionAtom> atoms = parseAtoms(rawAtoms);
        int ttl = ttlSeconds == null ? DEFAULT_TTL_SECONDS : ttlSeconds;
        if (ttl < MIN_TTL_SECONDS || ttl > MAX_TTL_SECONDS) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "ttlSeconds must be between " + MIN_TTL_SECONDS + " and " + MAX_TTL_SECONDS);
        }
        requireWithinCallerAtoms(actorUuid, workspaceUuid, atoms);
        UUID principalId = leafPrincipalId(sessionId);
        Instant now = Instant.now();
        SessionTemporaryGrant row = new SessionTemporaryGrant(
                UUID.randomUUID(), resolved.session().getId(), workspaceUuid, principalId, atoms,
                actorUuid, now, now.plusSeconds(ttl), null, null);
        store.insert(row);
        auditLogger.record(sessionId, AUDIT_TOOL, AUDIT_GRANTED,
                "grantId=" + row.id() + " atoms=" + row.atomLabels()
                        + " expiresAt=" + row.expiresAt(),
                workspaceId, actorId);
        return row;
    }
    @Transactional(readOnly = true)
    public List<SessionTemporaryGrant> list(String actorId, String workspaceId, String sessionId) {
        sessionReadAccess.requireReadable(actorId, workspaceId, sessionId);
        return store.listLive(parseUuid(sessionId), Instant.now());
    }
    @Transactional
    public SessionTemporaryGrant revoke(String actorId, String workspaceId, String sessionId,
                                        String grantId) {
        sessionReadAccess.requireReadable(actorId, workspaceId, sessionId);
        UUID grantUuid = parseUuid(grantId);
        UUID sessionUuid = parseUuid(sessionId);
        if (grantUuid == null || sessionUuid == null) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "TEMPORARY_GRANT_NOT_FOUND",
                    "temporary grant not found");
        }
        Instant now = Instant.now();
        SessionTemporaryGrant existing = store.findLiveById(grantUuid, now)
                .filter(row -> sessionUuid.equals(row.sessionId()))
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                        "TEMPORARY_GRANT_NOT_FOUND", "temporary grant not found"));
        int updated = store.revoke(grantUuid, sessionUuid, parseUuid(actorId), now);
        if (updated == 0) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "TEMPORARY_GRANT_NOT_FOUND",
                    "temporary grant not found");
        }
        auditLogger.record(sessionId, AUDIT_TOOL, AUDIT_REVOKED,
                "grantId=" + grantUuid + " atoms=" + existing.atomLabels(), workspaceId, actorId);
        return existing;
    }
    private void requireWithinCallerAtoms(UUID actorId, UUID workspaceId,
                                          List<GrantIntersectionEvaluator.PermissionAtom> atoms) {
        Set<GrantIntersectionEvaluator.PermissionAtom> held =
                requesterAuthority.actionPermissions(actorId, workspaceId);
        for (GrantIntersectionEvaluator.PermissionAtom atom : atoms) {
            if (PermissionAtomCatalog.isCapabilityAtom(atom.actionClass())) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "a temporary grant cannot carry capability atom " + atom.actionClass());
            }
            boolean covered = false;
            for (GrantIntersectionEvaluator.PermissionAtom mine : held) {
                if (!atom.actionClass().equals(mine.actionClass())) {
                    continue;
                }
                if (coversResource(mine.resource(), atom.resource())) {
                    covered = true;
                    break;
                }
            }
            if (!covered) {
                throw new CpApiException(HttpStatus.FORBIDDEN, "PRIVILEGE_ESCALATION",
                        "Cannot grant an atom the caller does not hold: "
                                + atom.actionClass() + "@" + atom.resource());
            }
        }
    }
    static boolean coversResource(String heldResource, String requestedResource) {
        ResourceIdentity.FsKey held = ResourceIdentity.parseDeclaration(heldResource);
        ResourceIdentity.FsKey wanted = ResourceIdentity.parseDeclaration(requestedResource);
        if (held != null && wanted != null) {
            return held.rootScopeId().equals(wanted.rootScopeId())
                    && relativePrefix(held.relativePath(), wanted.relativePath());
        }
        if (held != null || wanted != null) {
            return false;
        }
        if (heldResource == null || requestedResource == null) {
            return false;
        }
        return "*".equals(heldResource) || heldResource.equals(requestedResource);
    }
    private static boolean relativePrefix(String prefix, String path) {
        String base = prefix == null ? "" : prefix;
        String target = path == null ? "" : path;
        if (base.isEmpty()) {
            return true;
        }
        return target.equals(base) || target.startsWith(base + "/");
    }
    private List<GrantIntersectionEvaluator.PermissionAtom> parseAtoms(JsonNode rawAtoms) {
        if (rawAtoms == null || !rawAtoms.isArray() || rawAtoms.isEmpty()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "atoms must be a non-empty array of {actionClass, resource?}");
        }
        if (rawAtoms.size() > MAX_ATOMS) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "at most " + MAX_ATOMS + " atoms may be issued at once");
        }
        List<GrantIntersectionEvaluator.PermissionAtom> atoms = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (JsonNode node : rawAtoms) {
            if (node == null || !node.isObject()) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "each atom must be an object");
            }
            JsonNode actionClass = node.get("actionClass");
            JsonNode resource = node.get("resource");
            if (actionClass == null || !actionClass.isTextual()
                    || (resource != null && !resource.isTextual())) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "each atom requires a string actionClass and an optional string resource");
            }
            atomFields(node);
            if (PermissionAtomCatalog.isCapabilityAtom(actionClass.asText())) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "a temporary grant cannot carry capability atom " + actionClass.asText());
            }
            GrantIntersectionEvaluator.PermissionAtom atom;
            try {
                atom = new GrantIntersectionEvaluator.PermissionAtom(actionClass.asText(),
                        resource == null ? "*" : resource.asText());
            } catch (IllegalArgumentException e) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", e.getMessage());
            }
            String key = atom.actionClass() + "|" + atom.resource();
            if (seen.add(key)) {
                atoms.add(atom);
            }
        }
        return List.copyOf(atoms);
    }
    private static void atomFields(JsonNode node) {
        node.propertyNames().forEach(field -> {
            if (!"actionClass".equals(field) && !"resource".equals(field)) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "unknown atom field: " + field);
            }
        });
    }
    private UUID leafPrincipalId(String sessionId) {
        UUID sessionUuid = parseUuid(sessionId);
        String principalId = sessionUuid == null ? null
                : sessionReadService.findById(sessionUuid)
                        .map(SessionReadService.SessionPathView::agentPrincipalId)
                        .orElse(null);
        UUID principalUuid = parseUuid(principalId);
        if (principalUuid == null) {
            throw new CpApiException(HttpStatus.CONFLICT, "SESSION_PRINCIPAL_MISSING",
                    "the session has no agent principal to grant to");
        }
        return principalUuid;
    }
    private static UUID parseUuid(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value.trim());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
    public static List<Map<String, Object>> atomViews(SessionTemporaryGrant row) {
        List<Map<String, Object>> views = new ArrayList<>();
        for (GrantIntersectionEvaluator.PermissionAtom atom : row.atoms()) {
            Map<String, Object> view = new java.util.LinkedHashMap<>();
            view.put("actionClass", atom.actionClass());
            view.put("resource", atom.resource());
            views.add(view);
        }
        return views;
    }
}
