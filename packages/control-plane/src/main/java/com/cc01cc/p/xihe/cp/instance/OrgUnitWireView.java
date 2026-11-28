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

    public record Node(UUID id, String name, UUID parentId, int depth, boolean hasChildren) {}

    public record NodeList(List<Node> nodes) {}

    /** Create response: the id plus the materialized path (the contract's one place for `path`). */
    public record Created(UUID id, String path) {}

    /**
     * task-1577: {@code ownership} is the stored {@code agent_principals.ownership} fact
     * ({@code USER} | {@code INSTANCE}) for an {@code agent_principal} row, and {@code null} for a
     * {@code human} row.
     *
     * <p><b>Why humans carry no value</b>: V170 defines the domain on {@code agent_principals} only
     * and explicitly refuses an "unknown" third state (D-1533). A membership row's {@code human}
     * subject ({@code users}) has no {@code ownership} column at all, so any value written here
     * would be an invention — and "the UI can guess USER for humans" is exactly the inference this
     * projection removes. {@code null} means "this member kind has no ownership axis", which a
     * client renders as "not applicable" rather than as a guessed side.</p>
     */
    public record Member(String memberKind, UUID memberId, UUID orgUnitId, String displayName,
                         String ownership) {}

    public record MemberList(List<Member> members) {}

    /**
     * task-985: one row of the "add a member" candidate picker. Deliberately no {@code orgUnitId}:
     * a candidate by definition belongs to no unit, and carrying a field the server never fills
     * would invite a client to read absence as "somewhere else".
     */
    /**
     * task-1577: same {@code ownership} rule as {@link Member#ownership()} — the stored value for an
     * {@code agent_principal} candidate, {@code null} for a {@code human} candidate. Both read faces
     * carry the same column so the picker and the member list cannot disagree about a subject.
     */
    public record MemberCandidate(String memberKind, UUID memberId, String displayName,
                                  String ownership) {}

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
