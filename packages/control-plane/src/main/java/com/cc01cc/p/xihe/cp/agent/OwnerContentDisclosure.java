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

/**
 * D-2007/task-2001: the one answer to "may this viewer receive this row?"
 *
 * <p>Visibility and disclosure are two decisions. A resource row may be visible to an Owner,
 * a member or a subscriber while its body still belongs to another data subject. This service
 * owns only the second decision: whether the body may cross the partition boundary, and which
 * evidence must be written when it does.</p>
 *
 * <p>All facts are server-derived. The caller supplies the persisted partition owner, the
 * authored Agent, the resource type/id and the authenticated actor. A request body cannot
 * supply a target user. The same-id partition is always visible to its subject; a different
 * partition is metadata-only until {@link AgentUserDataReadGuard} evaluates the Agent's
 * four-tier policy.</p>
 *
 * <p>Content reads go through {@link AgentUserDataReadGuard#read}: one allowed read yields
 * exactly one durable audit row and one durable notice in the same transaction. List and range
 * projection ask {@link #mayListMetadata} or {@link #mayReadBody}; those calls write nothing
 * and must never be used to return a body. They intentionally run without a surrounding
 * transaction: the guard's refusal is an expected branch, and catching it inside a transaction
 * would mark the whole projection rollback-only.</p>
 */
@Service
public class OwnerContentDisclosure {

    private final AgentUserDataReadGuard readGuard;
    private final JdbcTemplate jdbc;

    public OwnerContentDisclosure(AgentUserDataReadGuard readGuard, JdbcTemplate jdbc) {
        this.readGuard = readGuard;
        this.jdbc = jdbc;
    }

    /**
     * Projection decision for a list or range read. Never writes audit or notice.
     *
     * <p>Visible rows in the viewer's own partition are returned whole; rows in another
     * partition are returned as metadata. A row is hidden only when the viewer is not even
     * allowed to know that the partition exists. The returned decision carries the masked
     * reason so the caller cannot silently drop the row.</p>
     */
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

    /**
     * Single-resource body read: re-evaluates the four-tier policy, then executes the supplier.
     * The guard writes audit and notice before returning the body, and rolls all of it back on
     * failure.
     */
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

    /**
     * Single-resource read for a wire caller that must answer metadata instead of a bare 403 when
     * the four-tier policy refuses the body.
     *
     * <p>The metadata question is evaluated first so an unknown target or a non-Owner still gets
     * a refusal rather than an existence oracle. The body path then delegates to
     * {@link AgentUserDataReadGuard#read}, which writes the one durable audit row and one notice
     * before running the supplier. A policy/consent/break-glass refusal is converted to the same
     * masked decision used by list projection; no audit or notice is written on that branch.</p>
     *
     * <p>This method deliberately has no surrounding transaction. The guard opens its own
     * transaction for the evidence + supplier and rolls it back on failure; catching an expected
     * refusal outside that boundary cannot mark a larger request transaction rollback-only.</p>
     */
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

    /**
     * Metadata visibility for a protected row: the Owner may know the row exists, but the body
     * stays masked. Writes nothing.
     */
    public boolean mayListMetadata(ResourceFact fact, UUID actorUserId) {
        requireFact(fact, actorUserId);
        if (fact.partitionOwnerUserId().equals(actorUserId)) {
            return true;
        }
        AgentFacts agent = requireAgent(fact.agentPrincipalId());
        return agent.ownerActorUserId().equals(actorUserId) && agent.protectedPartition()
                && mayListMetadata(fact, actorUserId, agent);
    }

    /**
     * Body visibility without writing evidence. For projection code only; the single-resource
     * read must call {@link #read} so one allowed body has one audit and one notice.
     */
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

    /**
     * Server-derived facts for one protected row. If the row genuinely has no partition owner
     * or no authoring Agent, callers must pass {@code null} so the decision fails closed rather
     * than falling back to a request-supplied identity.
     */
    public record ResourceFact(UUID partitionOwnerUserId, UUID agentPrincipalId,
                               String resourceType, String resourceId, String reason) {
    }

    /**
     * @param masked the row is shown to the viewer but its body is withheld
     * @param hidden the row must not appear at all
     * @param maskedReason the stable reason a masked row carries; empty when not masked
     */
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

    /**
     * Body + disclosure decision for one single-resource read.
     *
     * <p>When {@code masked} is true, {@code content} is null; callers must project persisted
     * metadata and must not run a second body query. When {@code masked} is false, the content is
     * the value returned by the supplier after the decision (and any evidence) committed.</p>
     */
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
