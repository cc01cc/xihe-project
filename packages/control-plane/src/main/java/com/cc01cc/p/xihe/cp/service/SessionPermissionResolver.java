package com.cc01cc.p.xihe.cp.service;

import com.cc01cc.p.xihe.cp.entity.WorkspaceMemberPermissionDefault;
import com.cc01cc.p.xihe.cp.policy.GrantIntersectionEvaluator;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.repository.WorkspaceMemberPermissionDefaultRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * task-1689: the one resolver for member base, workspace-default and session-permission atoms.
 *
 * <p>The default is an initialization template only. Effective runtime authorization remains
 * {@code base ∩ sessionPermission}; this class never participates in a live policy decision.</p>
 */
@Service
public class SessionPermissionResolver
        implements SessionParticipantService.WorkspaceDefaultPermissionSource {

    private static final Logger logger = LoggerFactory.getLogger(SessionPermissionResolver.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final GrantIntersectionEvaluator EVALUATOR = new GrantIntersectionEvaluator();

    private final ParticipantCapabilityService participantCapabilityService;
    private final WorkspaceMemberPermissionDefaultRepository defaults;

    public SessionPermissionResolver(ParticipantCapabilityService participantCapabilityService,
                                     WorkspaceMemberPermissionDefaultRepository defaults) {
        this.participantCapabilityService = participantCapabilityService;
        this.defaults = defaults;
    }

    /** The member's live base permission. Unreadable input fails closed to an empty set. */
    @Transactional(readOnly = true)
    public Set<GrantIntersectionEvaluator.PermissionAtom> basePermission(
            String workspaceId, String principalKind, UUID principalId) {
        if (principalId == null || workspaceId == null || workspaceId.isBlank()) {
            return Set.of();
        }
        try {
            JsonNode cap = participantCapabilityService.resolveParticipantCap(
                    new SessionParticipantService.Responder(null, principalKind, principalId),
                    UUID.fromString(workspaceId));
            return cap == null || !cap.isArray() ? Set.of() : EVALUATOR.parse(cap);
        } catch (RuntimeException unreadable) {
            logger.warn("[POLICY] event=member_permission_base_unavailable workspaceId={}"
                            + " principalKind={} principalId={} reason={}",
                    workspaceId, principalKind, principalId,
                    unreadable.getClass().getSimpleName());
            return Set.of();
        }
    }

    /** The configured workspace default, or empty when the member has no default row. */
    @Transactional(readOnly = true)
    public Optional<Set<GrantIntersectionEvaluator.PermissionAtom>> workspaceDefault(
            String workspaceId, String principalKind, UUID principalId) {
        if (principalId == null || workspaceId == null || workspaceId.isBlank()) {
            return Optional.empty();
        }
        Optional<WorkspaceMemberPermissionDefault> row = defaults
                .findByWorkspaceIdAndPrincipalKindAndPrincipalId(
                        UUID.fromString(workspaceId), principalKind, principalId);
        return row.map(value -> decode(value.getPermission()));
    }

    /**
     * The value stored as {@code session_permission} for a new participant.
     *
     * <p>No default row means {@code null}: the participant inherits the live base. A configured
     * default is intersected with the current base and stored explicitly, including an empty
     * array when the intersection is empty.</p>
     */
    public String[] newSessionPermission(String workspaceId, String principalKind,
                                         UUID principalId) {
        Optional<Set<GrantIntersectionEvaluator.PermissionAtom>> configured =
                workspaceDefault(workspaceId, principalKind, principalId);
        if (configured.isEmpty()) {
            return null;
        }
        Set<GrantIntersectionEvaluator.PermissionAtom> base =
                basePermission(workspaceId, principalKind, principalId);
        return encode(intersect(configured.get(), base));
    }

    public Set<GrantIntersectionEvaluator.PermissionAtom> intersect(
            Set<GrantIntersectionEvaluator.PermissionAtom> candidate,
            Set<GrantIntersectionEvaluator.PermissionAtom> base) {
        if (candidate == null || candidate.isEmpty() || base == null || base.isEmpty()) {
            return Set.of();
        }
        Set<GrantIntersectionEvaluator.PermissionAtom> result = new LinkedHashSet<>();
        for (GrantIntersectionEvaluator.PermissionAtom atom : candidate) {
            if (isSubset(Set.of(atom), base)) {
                result.add(atom);
            }
        }
        return Set.copyOf(result);
    }

    public boolean isSubset(Set<GrantIntersectionEvaluator.PermissionAtom> candidate,
                            Set<GrantIntersectionEvaluator.PermissionAtom> ceiling) {
        if (candidate == null || candidate.isEmpty()) {
            return true;
        }
        if (ceiling == null || ceiling.isEmpty()) {
            return false;
        }
        return candidate.stream().allMatch(atom -> ceiling.stream().anyMatch(grant ->
                grant.actionClass().equals(atom.actionClass())
                        && ToolFaceRegistry.resourceCovers(atom.actionClass(),
                        grant.resource(), atom.resource())));
    }

    public List<String> exceedingAtoms(
            Set<GrantIntersectionEvaluator.PermissionAtom> candidate,
            Set<GrantIntersectionEvaluator.PermissionAtom> base) {
        if (candidate == null || candidate.isEmpty()) {
            return List.of();
        }
        List<String> exceeding = new ArrayList<>();
        for (GrantIntersectionEvaluator.PermissionAtom atom : candidate) {
            if (!isSubset(Set.of(atom), base)) {
                exceeding.add(atom.actionClass() + "@" + atom.resource());
            }
        }
        exceeding.sort(String::compareTo);
        return List.copyOf(exceeding);
    }

    public String[] encode(Set<GrantIntersectionEvaluator.PermissionAtom> permissions) {
        if (permissions == null) {
            return null;
        }
        return permissions.stream()
                .sorted(Comparator.comparing(GrantIntersectionEvaluator.PermissionAtom::actionClass)
                        .thenComparing(GrantIntersectionEvaluator.PermissionAtom::resource))
                .map(SessionPermissionResolver::encodeAtom)
                .toArray(String[]::new);
    }

    public Set<GrantIntersectionEvaluator.PermissionAtom> decode(String[] encoded) {
        if (encoded == null) {
            return Set.of();
        }
        Set<GrantIntersectionEvaluator.PermissionAtom> atoms = new LinkedHashSet<>();
        for (String value : encoded) {
            try {
                JsonNode node = MAPPER.readTree(value);
                String actionClass = node == null ? null : node.path("actionClass").asText(null);
                String resource = node == null ? null : node.path("resource").asText(null);
                atoms.add(new GrantIntersectionEvaluator.PermissionAtom(actionClass, resource));
            } catch (RuntimeException | JsonProcessingException invalidAtom) {
                logger.warn("[POLICY] event=member_permission_default_unreadable reason={}",
                        invalidAtom.getClass().getSimpleName());
                return Set.of();
            }
        }
        return Set.copyOf(atoms);
    }

    public List<SessionParticipantService.PermissionAtomView> views(
            Set<GrantIntersectionEvaluator.PermissionAtom> permissions) {
        return permissions.stream()
                .sorted(Comparator.comparing(GrantIntersectionEvaluator.PermissionAtom::actionClass)
                        .thenComparing(GrantIntersectionEvaluator.PermissionAtom::resource))
                .map(atom -> new SessionParticipantService.PermissionAtomView(
                        atom.actionClass(), atom.resource()))
                .toList();
    }

    @Override
    public JsonNode permissionsFor(String workspaceId, String principalKind, UUID principalId) {
        Optional<Set<GrantIntersectionEvaluator.PermissionAtom>> configured =
                workspaceDefault(workspaceId, principalKind, principalId);
        if (configured.isEmpty()) {
            return null;
        }
        ArrayNode array = MAPPER.createArrayNode();
        for (SessionParticipantService.PermissionAtomView atom : views(configured.get())) {
            ObjectNode node = array.addObject();
            node.put("actionClass", atom.actionClass());
            node.put("resource", atom.resource());
        }
        return array;
    }

    private static String encodeAtom(GrantIntersectionEvaluator.PermissionAtom atom) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("actionClass", atom.actionClass());
        node.put("resource", atom.resource());
        try {
            return MAPPER.writeValueAsString(node);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Unable to encode member permission default", failure);
        }
    }
}
