package com.cc01cc.p.xihe.cp.agent;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

@Service
public class OwnerContentDisclosure {
    private final AgentUserDataReadGuard readGuard;
    private final JdbcTemplate jdbc;
    public OwnerContentDisclosure(AgentUserDataReadGuard readGuard, JdbcTemplate jdbc) {
        this.readGuard = readGuard;
        this.jdbc = jdbc;
    }
    public Decision project(ResourceFact fact, UUID actorUserId) {
        requireFact(fact, actorUserId);
        if (fact.partitionOwnerUserId().equals(actorUserId)) {
            return Decision.visible();
        }
        AgentFacts agent = requireAgent(fact.agentPrincipalId());
        if (!agent.ownerActorUserId().equals(actorUserId)) {
            return Decision.notVisible();
        }
        if (!agent.protectedPartition()) {
            return Decision.notVisible();
        }
        if (!mayListMetadata(fact, actorUserId, agent)) {
            return Decision.notVisible();
        }
        return mayReadBody(fact, actorUserId, agent)
                ? Decision.visible()
                : Decision.masked(reasonFor(agent.contentVisibilityPolicy()));
    }
    @Transactional
    public <T> T read(ResourceFact fact, UUID actorUserId, Supplier<T> contentRead) {
        requireFact(fact, actorUserId);
        if (fact.partitionOwnerUserId().equals(actorUserId)) {
            return requireContent(contentRead.get());
        }
        AgentFacts agent = requireAgent(fact.agentPrincipalId());
        if (!agent.ownerActorUserId().equals(actorUserId) || !agent.protectedPartition()) {
            throw forbidden("OWNER_CONTENT_DISCLOSURE_FORBIDDEN",
                    "Only the Agent Owner may read another subject's partition");
        }
        requireMetadataAccess(fact, actorUserId, agent);
        return readGuard.read(new AgentUserDataReadGuard.ReadRequest(
                fact.partitionOwnerUserId(), fact.agentPrincipalId(), fact.resourceType(),
                fact.resourceId(), actorUserId, agent.contentVisibilityPolicy(), fact.reason()),
                () -> requireContent(contentRead.get()));
    }
    public <T> ReadResult<T> readOrMask(ResourceFact fact, UUID actorUserId,
                                        Supplier<T> contentRead) {
        requireFact(fact, actorUserId);
        if (fact.partitionOwnerUserId().equals(actorUserId)) {
            return ReadResult.visible(requireContent(contentRead.get()));
        }
        AgentFacts agent = requireAgent(fact.agentPrincipalId());
        if (!agent.ownerActorUserId().equals(actorUserId) || !agent.protectedPartition()) {
            throw forbidden("OWNER_CONTENT_DISCLOSURE_FORBIDDEN",
                    "Only the Agent Owner may read another subject's partition");
        }
        requireMetadataAccess(fact, actorUserId, agent);
        try {
            T content = readGuard.read(new AgentUserDataReadGuard.ReadRequest(
                    fact.partitionOwnerUserId(), fact.agentPrincipalId(), fact.resourceType(),
                    fact.resourceId(), actorUserId, agent.contentVisibilityPolicy(), fact.reason()),
                    () -> requireContent(contentRead.get()));
            return ReadResult.visible(content);
        } catch (CpApiException denied) {
            if (isMaskableContentRefusal(denied.getCode())) {
                return ReadResult.masked(reasonFor(agent.contentVisibilityPolicy()));
            }
            throw denied;
        }
    }
    public boolean mayListMetadata(ResourceFact fact, UUID actorUserId) {
        requireFact(fact, actorUserId);
        if (fact.partitionOwnerUserId().equals(actorUserId)) {
            return true;
        }
        AgentFacts agent = requireAgent(fact.agentPrincipalId());
        return agent.ownerActorUserId().equals(actorUserId) && agent.protectedPartition()
                && mayListMetadata(fact, actorUserId, agent);
    }
    public boolean mayReadBody(ResourceFact fact, UUID actorUserId) {
        requireFact(fact, actorUserId);
        if (fact.partitionOwnerUserId().equals(actorUserId)) {
            return true;
        }
        AgentFacts agent = requireAgent(fact.agentPrincipalId());
        return agent.ownerActorUserId().equals(actorUserId) && agent.protectedPartition()
                && mayReadBody(fact, actorUserId, agent);
    }
    private boolean mayListMetadata(ResourceFact fact, UUID actorUserId, AgentFacts agent) {
        try {
            readGuard.authorizeMetadata(new AgentUserDataReadGuard.ReadRequest(
                    fact.partitionOwnerUserId(), fact.agentPrincipalId(), fact.resourceType(),
                    fact.resourceId(), actorUserId, agent.contentVisibilityPolicy(), null));
            return true;
        } catch (RuntimeException denied) {
            return false;
        }
    }
    private boolean mayReadBody(ResourceFact fact, UUID actorUserId, AgentFacts agent) {
        try {
            readGuard.authorize(new AgentUserDataReadGuard.ReadRequest(
                    fact.partitionOwnerUserId(), fact.agentPrincipalId(), fact.resourceType(),
                    fact.resourceId(), actorUserId, agent.contentVisibilityPolicy(), fact.reason()));
            return true;
        } catch (RuntimeException denied) {
            return false;
        }
    }
    private void requireMetadataAccess(ResourceFact fact, UUID actorUserId, AgentFacts agent) {
        if (!mayListMetadata(fact, actorUserId, agent)) {
            throw forbidden("OWNER_CONTENT_DISCLOSURE_FORBIDDEN",
                    "The protected row is not visible to this viewer");
        }
    }
    private AgentFacts requireAgent(UUID agentPrincipalId) {
        List<AgentFacts> rows = jdbc.query("""
                SELECT agent_owner_user_id, content_visibility_policy, data_partition
                FROM agent_principals
                WHERE id = ? AND disabled_at IS NULL
                """, (rs, rowNum) -> new AgentFacts(
                        rs.getObject("agent_owner_user_id", UUID.class),
                        rs.getString("content_visibility_policy"),
                        rs.getString("data_partition")), agentPrincipalId);
        if (rows.isEmpty()) {
            throw forbidden("OWNER_CONTENT_DISCLOSURE_FORBIDDEN",
                    "The Agent principal is unavailable");
        }
        return factsOf(rows.getFirst());
    }
    private static AgentFacts factsOf(AgentFacts row) {
        if (row.ownerActorUserId() == null || !validPolicy(row.contentVisibilityPolicy())) {
            throw forbidden("OWNER_CONTENT_DISCLOSURE_FORBIDDEN",
                    "The Agent principal lacks a valid owner or content policy");
        }
        return new AgentFacts(row.ownerActorUserId(), row.contentVisibilityPolicy(),
                row.dataPartition());
    }
    private static void requireFact(ResourceFact fact, UUID actorUserId) {
        if (fact == null || actorUserId == null
                || fact.partitionOwnerUserId() == null
                || fact.agentPrincipalId() == null
                || fact.resourceType() == null
                || fact.resourceId() == null) {
            throw forbidden("OWNER_CONTENT_DISCLOSURE_FORBIDDEN",
                    "Server-derived partition and resource facts are required");
        }
        if (!AgentUserDataConsentService.RESOURCE_TYPES.contains(fact.resourceType())
                || fact.resourceId().isBlank() || fact.resourceId().length() > 200) {
            throw forbidden("OWNER_CONTENT_DISCLOSURE_FORBIDDEN",
                    "The protected resource identity is invalid");
        }
    }
    private static boolean validPolicy(String policy) {
        return AgentPrincipal.CONTENT_VISIBILITY_OWNER_METADATA_ONLY.equals(policy)
                || AgentPrincipal.CONTENT_VISIBILITY_OWNER_CONTENT_WITH_CONSENT.equals(policy)
                || AgentPrincipal.CONTENT_VISIBILITY_OWNER_CONTENT_ALWAYS.equals(policy)
                || AgentPrincipal.CONTENT_VISIBILITY_BREAK_GLASS_ONLY.equals(policy);
    }
    private static boolean isMaskableContentRefusal(String code) {
        return "AGENT_OWNER_CONTENT_FORBIDDEN".equals(code)
                || "AGENT_USER_DATA_CONSENT_REQUIRED".equals(code)
                || "AGENT_OWNER_BREAK_GLASS_FORBIDDEN".equals(code)
                || "AGENT_OWNER_BREAK_GLASS_REASON_REQUIRED".equals(code);
    }
    private static <T> T requireContent(T content) {
        if (content == null) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "USER_DATA_RESOURCE_NOT_FOUND",
                    "Resource not found");
        }
        return content;
    }
    private static String reasonFor(String policy) {
        return switch (policy) {
            case AgentPrincipal.CONTENT_VISIBILITY_OWNER_METADATA_ONLY -> "owner_metadata_only";
            case AgentPrincipal.CONTENT_VISIBILITY_OWNER_CONTENT_WITH_CONSENT ->
                    "owner_content_with_consent";
            case AgentPrincipal.CONTENT_VISIBILITY_BREAK_GLASS_ONLY -> "break_glass_only";
            default -> "owner_content_forbidden";
        };
    }
    private static CpApiException forbidden(String code, String detail) {
        return new CpApiException(HttpStatus.FORBIDDEN, code, detail);
    }
    public record ResourceFact(UUID partitionOwnerUserId, UUID agentPrincipalId,
                               String resourceType, String resourceId, String reason) {
    }
    public record Decision(boolean masked, boolean hidden, String maskedReason) {
        public static Decision visible() {
            return new Decision(false, false, null);
        }
        public static Decision masked(String maskedReason) {
            return new Decision(true, false, maskedReason);
        }
        public static Decision notVisible() {
            return new Decision(false, true, null);
        }
    }
    public record ReadResult<T>(Decision decision, T content) {
        public static <T> ReadResult<T> visible(T content) {
            return new ReadResult<>(Decision.visible(), content);
        }
        public static <T> ReadResult<T> masked(String maskedReason) {
            return new ReadResult<>(Decision.masked(maskedReason), null);
        }
    }
    private record AgentFacts(UUID ownerActorUserId, String contentVisibilityPolicy,
                              String dataPartition) {
        boolean protectedPartition() {
            return AgentPrincipal.DATA_PARTITION_ACTING_USER.equals(dataPartition);
        }
    }
}
