package com.cc01cc.p.xihe.cp.instance;

import java.util.List;
import java.util.UUID;

public final class OrgUnitWireView {
    public record Node(UUID id, String name, UUID parentId, int depth, boolean hasChildren,
                       String kind) {
        public Node(UUID id, String name, UUID parentId, int depth, boolean hasChildren) {
            this(id, name, parentId, depth, hasChildren, null);
        }
    }
    public record NodeList(List<Node> nodes) {}
    public record Created(UUID id, String path) {}
    public record Member(String memberKind, UUID memberId, UUID orgUnitId, String displayName,
                         String origin) {}
    public record MemberList(List<Member> members) {}
    public record MemberCandidate(String memberKind, UUID memberId, String displayName,
                                  String origin) {}
    public record MemberCandidateList(List<MemberCandidate> candidates) {}
    public record PresetBindings(List<UUID> presetIds) {}
    public record MemberMoved(UUID memberId, UUID fromOrgUnitId, UUID toOrgUnitId,
                              List<UUID> affectedWorkspaceIds, String auditEvent) {}
    private OrgUnitWireView() {}
}
