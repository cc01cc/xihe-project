package com.cc01cc.p.xihe.cp.instance;

import java.util.List;
import java.util.UUID;

/**
 * PLAN-0773 M2-11 wire shapes for the org-unit endpoints.
 *
 * <p>Deliberately separate from the repository rows: the response is a contract
 * ({@code openapi.yaml} `OrgUnitNode` / `OrgUnitMemberView`), and the rows are storage. Reusing the
 * row record as the response body would let a column rename silently break the contract — the
 * schemas carry `additionalProperties: false`, so an extra field is not a harmless addition
 * either.</p>
 *
 * <p>`path` is absent on purpose: it is a materialized index (design §3.1), not a client-facing
 * identity, and exposing it would invite a client to derive parentage from it while the truth is
 * `parentId`. The one place it is returned is the create response, where the contract says so.</p>
 */
public final class OrgUnitWireView {

    /**
     * One org-tree node.
     *
     * <p>{@code kind} (task-1909) is {@code root} / {@code central} / {@code team}, parsed from the
     * stored column by the service. It is a component of the record rather than an omitted field
     * because the response contract carries {@code additionalProperties: false}: a serializer that
     * added the property only when non-null would violate the schema for every node without a kind,
     * and a client that branched on presence would read absence as a fourth vocabulary value.
     * A {@code null} here therefore means "this caller did not read the column" (a fixture or a
     * half-built node), never "a kind outside the three".</p>
     */
    public record Node(UUID id, String name, UUID parentId, int depth, boolean hasChildren,
                       String kind) {

        /** Convenience for callers that build a node without the kind (pre-1909 shape). */
        public Node(UUID id, String name, UUID parentId, int depth, boolean hasChildren) {
            this(id, name, parentId, depth, hasChildren, null);
        }
    }

    public record NodeList(List<Node> nodes) {}

    /** Create response: the id plus the materialized path (the contract's one place for `path`). */
    public record Created(UUID id, String path) {}

    /** {@code origin} is the agent provenance; it is null for a human member. */
    public record Member(String memberKind, UUID memberId, UUID orgUnitId, String displayName,
                         String origin) {}

    public record MemberList(List<Member> members) {}

    /**
     * task-985: one row of the "add a member" candidate picker. Deliberately no {@code orgUnitId}:
     * a candidate by definition belongs to no unit, and carrying a field the server never fills
     * would invite a client to read absence as "somewhere else".
     */
    /** Same {@code origin} rule as {@link Member#origin()}: agent provenance, null for a human. */
    public record MemberCandidate(String memberKind, UUID memberId, String displayName,
                                  String origin) {}

    public record MemberCandidateList(List<MemberCandidate> candidates) {}
    /**
     * G1 (M2-10b): the move response. {@code affectedWorkspaceIds} is <b>always present</b> — an
     * empty array is a real answer (no workspace is affected), and a client that branches on
     * presence rather than emptiness is the one thing this shape must not allow.
     */
    /** Stored binding set, ordered by preset id (the contract's byte-identical-reads guarantee). */
    public record PresetBindings(List<UUID> presetIds) {}

    public record MemberMoved(UUID memberId, UUID fromOrgUnitId, UUID toOrgUnitId,
                              List<UUID> affectedWorkspaceIds, String auditEvent) {}

    private OrgUnitWireView() {}
}
