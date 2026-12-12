package com.cc01cc.p.xihe.cp.chat.service;

import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.policy.GrantIntersectionEvaluator;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** Wake config validation and session permission atom resolution. */
final class SessionParticipantPermissionSupport {
    private static final Logger logger = LoggerFactory.getLogger(SessionParticipantService.class);
    private final SessionParticipantService owner;
    private final SessionParticipantRepository participantRepository;
    private final ParticipantCapabilityService participantCapabilityService;
    private final SessionParticipantService.WorkspaceDefaultPermissionSource workspaceDefaultPermissionSource;

    SessionParticipantPermissionSupport(SessionParticipantService owner,
                                        SessionParticipantRepository participantRepository,
                                        ParticipantCapabilityService participantCapabilityService,
                                        SessionParticipantService.WorkspaceDefaultPermissionSource workspaceDefaultPermissionSource) {
        this.owner = owner;
        this.participantRepository = participantRepository;
        this.participantCapabilityService = participantCapabilityService;
        this.workspaceDefaultPermissionSource = workspaceDefaultPermissionSource;
    }
    Set<GrantIntersectionEvaluator.PermissionAtom> resolveBasePermissions(
            String principalKind, UUID principalId, String workspaceId) {
        if (participantCapabilityService == null || principalId == null
                || workspaceId == null || workspaceId.isBlank()) {
            return Set.of();
        }
        try {
            UUID workspaceUuid = UUID.fromString(workspaceId);
            JsonNode cap = participantCapabilityService.resolveParticipantCap(
                    new SessionParticipantService.Responder(null, principalKind, principalId), workspaceUuid);
            return cap == null || !cap.isArray()
                    ? Set.of() : new GrantIntersectionEvaluator().parse(cap);
        } catch (RuntimeException unreadable) {
            logger.warn("[POLICY] event=session_participant_base_unavailable participantId={}"
                            + " reason={}", principalId, unreadable.getClass().getSimpleName());
            return Set.of();
        }
    }
    String[] defaultSessionPermission(Session session, String principalKind,
                                              UUID principalId,
                                              Set<GrantIntersectionEvaluator.PermissionAtom> base) {
        if (workspaceDefaultPermissionSource == null || session == null
                || session.getWorkspaceId() == null
                || session.getWorkspaceId().isBlank()) {
            return null;
        }
        JsonNode requested = workspaceDefaultPermissionSource.permissionsFor(
                session.getWorkspaceId(), principalKind, principalId);
        if (requested == null || !requested.isArray()) {
            return null;
        }
        try {
            Set<GrantIntersectionEvaluator.PermissionAtom> defaults =
                    new GrantIntersectionEvaluator().parse(requested);
            return encodePermissions(intersectWithBase(defaults, base));
        } catch (RuntimeException invalidDefault) {
            logger.warn("[POLICY] event=session_workspace_default_unavailable workspaceId={}"
                            + " reason={}", session.getWorkspaceId(),
                    invalidDefault.getClass().getSimpleName());
            return null;
        }
    }
    Set<GrantIntersectionEvaluator.PermissionAtom> validateSessionPermission(
            List<SessionParticipantService.PermissionAtomInput> requested,
            Set<GrantIntersectionEvaluator.PermissionAtom> base) {
        Set<GrantIntersectionEvaluator.PermissionAtom> atoms = new java.util.LinkedHashSet<>();
        if (requested == null) {
            return atoms;
        }
        for (SessionParticipantService.PermissionAtomInput input : requested) {
            if (input == null || input.actionClass() == null || input.actionClass().isBlank()) {
                throw new CpApiException(HttpStatus.BAD_REQUEST,
                        "PARTICIPANT_INVALID_SESSION_PERMISSION",
                        "sessionPermission atoms require actionClass");
            }
            try {
                atoms.add(new GrantIntersectionEvaluator.PermissionAtom(
                        input.actionClass().trim(), input.resource()));
            } catch (IllegalArgumentException invalidAtom) {
                throw new CpApiException(HttpStatus.BAD_REQUEST,
                        "PARTICIPANT_INVALID_SESSION_PERMISSION",
                        "sessionPermission contains an invalid atom: " + input.actionClass(),
                        invalidAtom);
            }
        }
        List<String> exceeding = atoms.stream()
                .filter(atom -> !isCoveredBy(atom, base))
                .map(SessionParticipantPermissionSupport::atomLabel)
                .distinct().sorted().toList();
        if (!exceeding.isEmpty()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST,
                    "PARTICIPANT_SESSION_PERMISSION_EXCEEDS_BASE",
                    "sessionPermission cannot exceed the participant's base permission")
                    .withExtra(Map.of("exceedingAtoms", exceeding));
        }
        return atoms;
    }
    static Set<GrantIntersectionEvaluator.PermissionAtom> intersectWithBase(
            Set<GrantIntersectionEvaluator.PermissionAtom> candidate,
            Set<GrantIntersectionEvaluator.PermissionAtom> base) {
        if (candidate == null || candidate.isEmpty() || base == null || base.isEmpty()) {
            return Set.of();
        }
        Set<GrantIntersectionEvaluator.PermissionAtom> intersection =
                new java.util.LinkedHashSet<>();
        for (GrantIntersectionEvaluator.PermissionAtom atom : candidate) {
            if (isCoveredBy(atom, base)) {
                intersection.add(atom);
            }
        }
        return Set.copyOf(intersection);
    }
    static boolean isCoveredBy(GrantIntersectionEvaluator.PermissionAtom candidate,
                                       Set<GrantIntersectionEvaluator.PermissionAtom> base) {
        return base.stream().anyMatch(atom ->
                atom.actionClass().equals(candidate.actionClass())
                        && ToolFaceRegistry.resourceCovers(candidate.actionClass(),
                        atom.resource(), candidate.resource()));
    }
    static String[] encodePermissions(
            Set<GrantIntersectionEvaluator.PermissionAtom> permissions) {
        List<String> encoded = permissions.stream()
                .sorted(Comparator.comparing(GrantIntersectionEvaluator.PermissionAtom::actionClass)
                        .thenComparing(GrantIntersectionEvaluator.PermissionAtom::resource))
                .map(atom -> {
                    ObjectNode node = SessionParticipantService.PERMISSION_MAPPER.createObjectNode();
                    node.put("actionClass", atom.actionClass());
                    node.put("resource", atom.resource());
                    try {
                        return SessionParticipantService.PERMISSION_MAPPER.writeValueAsString(node);
                    } catch (tools.jackson.core.JacksonException failure) {
                        throw new IllegalStateException("Unable to encode session permission", failure);
                    }
                })
                .toList();
        return encoded.toArray(String[]::new);
    }
    static Set<GrantIntersectionEvaluator.PermissionAtom> decodePermissions(
            String[] encoded) {
        if (encoded == null) {
            return null;
        }
        Set<GrantIntersectionEvaluator.PermissionAtom> atoms = new java.util.LinkedHashSet<>();
        for (String value : encoded) {
            try {
                JsonNode node = SessionParticipantService.PERMISSION_MAPPER.readTree(value);
                JsonNode action = node == null ? null : node.get("actionClass");
                JsonNode resource = node == null ? null : node.get("resource");
                if (action == null || !action.isTextual()
                        || (resource != null && !resource.isTextual())) {
                    throw new IllegalArgumentException("invalid stored permission atom");
                }
                atoms.add(new GrantIntersectionEvaluator.PermissionAtom(action.asText(),
                        resource == null ? "*" : resource.asText()));
            } catch (RuntimeException invalidAtom) {
                logger.warn("[POLICY] event=session_participant_permission_unreadable reason={}",
                        invalidAtom.getClass().getSimpleName());
                return Set.of();
            }
        }
        return Set.copyOf(atoms);
    }
    static List<SessionParticipantService.PermissionAtomView> permissionViews(
            Set<GrantIntersectionEvaluator.PermissionAtom> permissions) {
        return permissions.stream()
                .sorted(Comparator.comparing(GrantIntersectionEvaluator.PermissionAtom::actionClass)
                        .thenComparing(GrantIntersectionEvaluator.PermissionAtom::resource))
                .map(atom -> new SessionParticipantService.PermissionAtomView(atom.actionClass(), atom.resource()))
                .toList();
    }
    static String atomLabel(GrantIntersectionEvaluator.PermissionAtom atom) {
        return atom.actionClass() + "@" + atom.resource();
    }
    public Set<GrantIntersectionEvaluator.PermissionAtom> sessionPermissionCeiling(
            String sessionId, String participantId) {
        UUID sessionUuid = parseUuid(sessionId, "SESSION_NOT_FOUND");
        UUID participantUuid = parseUuid(participantId, "PARTICIPANT_NOT_FOUND");
        SessionParticipant row = participantRepository
                .findByIdAndSessionId(participantUuid, sessionUuid)
                .orElseThrow(() -> new IllegalArgumentException("SessionParticipantService.Responder participant not found"));
        return row.getSessionPermission() == null ? null : decodePermissions(row.getSessionPermission());
    }
    static UUID parseUuid(String value, String code) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, code, "A valid UUID is required");
        }
    }
    static CpApiException participantNotFound() {
        return new CpApiException(HttpStatus.NOT_FOUND, "PARTICIPANT_NOT_FOUND",
                "Session participant not found");
    }
    static CpApiException principalNotFound() {
        return new CpApiException(HttpStatus.NOT_FOUND, "PARTICIPANT_PRINCIPAL_NOT_FOUND",
                "The referenced principal does not exist");
    }
    static CpApiException capDenied() {
        return new CpApiException(HttpStatus.FORBIDDEN, "PARTICIPANT_CAP_DENIED",
                "You may only send as a participant you are authorized for");
    }
}
