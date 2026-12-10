package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.auth.entity.InstanceOwner;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.policy.AuthzContext;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.auth.repository.InstanceOwnerRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * D-2002 Agent Owner resolution and transfer.
 *
 * <p>The creator column is provenance only. A principal's owner is frozen at creation from the
 * first ACTIVE human in: creator, nearest human org-unit ancestor, workspace WS_OWNER, instance
 * owner. The field-derived {@code AGENT_OWNER_*} grants are derived by the policy read path, not
 * by a role name; transfer is a super-administrator action with durable audit.</p>
 */
@Service
public class AgentOwnerResolver {

    private final AgentPrincipalRepository principals;
    private final UserRepository users;
    private final JdbcTemplate jdbc;
    private final InstanceOwnerRepository owners;
    private final AuditLogger audit;
    private final ObjectMapper objectMapper;
    private final AuthzContext authz;

    public AgentOwnerResolver(AgentPrincipalRepository principals, UserRepository users,
                              JdbcTemplate jdbc, InstanceOwnerRepository owners,
                              AuditLogger audit, ObjectMapper objectMapper, AuthzContext authz) {
        this.principals = principals;
        this.users = users;
        this.jdbc = jdbc;
        this.owners = owners;
        this.audit = audit;
        this.objectMapper = objectMapper;
        this.authz = authz;
    }

    /** Freeze the owner for a new principal; a missing ACTIVE human is a hard refusal. */
    public UUID resolveForCreation(UUID creatorId, UUID workspaceContext) {
        Optional<UUID> creator = activeHuman(creatorId);
        if (creator.isPresent()) {
            return creator.get();
        }
        Optional<UUID> orgParent = nearestHumanOrgParentOfHuman(creatorId);
        if (orgParent.isPresent()) {
            return orgParent.get();
        }
        if (workspaceContext != null) {
            Optional<UUID> workspaceOwner = workspaceOwner(workspaceContext);
            if (workspaceOwner.isPresent()) {
                return workspaceOwner.get();
            }
        }
        Optional<UUID> instanceOwner = instanceOwner();
        if (instanceOwner.isPresent()) {
            return instanceOwner.get();
        }
        throw new CpApiException(HttpStatus.CONFLICT, "AGENT_OWNER_UNRESOLVED",
                "An agent principal must have an ACTIVE human owner");
    }

    /**
     * Transfer the owner. Only the super capability may do this; the old/new target must both be
     * usable humans, and the change is durable-audited in the caller's transaction.
     */
    @Transactional
    public AgentPrincipal transfer(UUID actorId, UUID principalId, UUID newOwnerId) {
        if (actorId == null || !authz.isInstanceSuper(actorId)) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "AGENT_OWNER_TRANSFER_FORBIDDEN",
                    "Only the instance SUPER_ADMIN may transfer an Agent Owner");
        }
        AgentPrincipal principal = principals.findByIdForUpdate(principalId)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                        "AGENT_PRINCIPAL_NOT_FOUND", "Agent principal not found"));
        UUID oldOwner = principal.getAgentOwnerUserId();
        UUID target = activeHuman(newOwnerId)
                .orElseThrow(() -> new CpApiException(HttpStatus.CONFLICT,
                        "AGENT_OWNER_INVALID", "The new Agent Owner must be an ACTIVE human"));
        if (newOwnerId.equals(principalId) || target.equals(principalId)) {
            throw new CpApiException(HttpStatus.CONFLICT, "AGENT_OWNER_INVALID",
                    "An agent cannot own itself");
        }
        if (oldOwner != null && oldOwner.equals(target)) {
            return principal;
        }
        principal.setAgentOwnerUserId(target);
        AgentPrincipal saved = principals.saveAndFlush(principal);
        ObjectNode detail = objectMapper.createObjectNode();
        detail.put("from", oldOwner == null ? null : oldOwner.toString());
        detail.put("to", target.toString());
        detail.put("authorizationAction", "AGENT_OWNER_TRANSFER");
        audit.recordDurableChange(actorId.toString(), null, "agent_ownership_transferred",
                "agent_principal", principalId.toString(), detail.toString());
        return saved;
    }

    public boolean isUsableOwner(UUID ownerId) {
        return ownerId != null && activeHuman(ownerId).isPresent();
    }

    private Optional<UUID> activeHuman(UUID userId) {
        if (userId == null) {
            return Optional.empty();
        }
        return users.findUsableHumanById(userId)
                .map(User::getId);
    }

    /**
     * Walk upward from the creator's org unit to the nearest ancestor unit that contains an ACTIVE
     * human. Sibling and descendant humans do not count; the shortest ancestor path wins.
     */
    private Optional<UUID> nearestHumanOrgParentOfHuman(UUID userId) {
        List<UUID> rows = jdbc.query(
                "SELECT hm.member_id FROM org_unit_members origin_membership"
                        + " JOIN org_units origin ON origin.id = origin_membership.org_unit_id"
                        + " JOIN org_units ancestor ON ancestor.path <@ origin.path"
                        + " AND ancestor.id <> origin.id"
                        + " JOIN org_unit_members hm ON hm.org_unit_id = ancestor.id"
                        + " AND hm.member_kind = 'human'"
                        + " JOIN users u ON u.id = hm.member_id"
                        + " WHERE origin_membership.member_kind = 'human'"
                        + " AND origin_membership.member_id = ?"
                        + " AND u.status = 'ACTIVE' AND u.deleted_at IS NULL"
                        + " ORDER BY ancestor.depth DESC, hm.member_id LIMIT 50",
                (rs, i) -> rs.getObject(1, UUID.class), userId);
        return rows.stream()
                .filter(candidate -> candidate != null && !candidate.equals(userId))
                .filter(this::isUsableOwner)
                .findFirst();
    }

    private Optional<UUID> workspaceOwner(UUID workspaceId) {
        // The workspace membership seam already excludes disabled/soft-deleted humans and is the
        // only owner read; do not duplicate WS_OWNER role-name SQL here.
        return jdbc.query(
                        "SELECT b.subject_id FROM grant_preset_bindings b"
                                + " JOIN grant_presets r ON r.id = b.role_id"
                                + " JOIN users u ON u.id = b.subject_id"
                                + " WHERE b.subject_type = 'user' AND b.scope_type = 'workspace'"
                                + " AND b.scope_id = ? AND r.name = 'WS_OWNER'"
                                + " AND u.status = 'ACTIVE' AND u.deleted_at IS NULL"
                                + " ORDER BY b.granted_at, b.subject_id LIMIT 1",
                        (rs, i) -> rs.getObject(1, UUID.class), workspaceId)
                .stream().findFirst();
    }

    private Optional<UUID> instanceOwner() {
        return owners.findById(InstanceOwner.SINGLETON_ID)
                .map(InstanceOwner::getOwnerUserId)
                .filter(this::isUsableOwner);
    }

}
