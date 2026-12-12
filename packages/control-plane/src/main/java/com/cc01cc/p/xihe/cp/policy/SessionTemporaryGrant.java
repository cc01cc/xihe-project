package com.cc01cc.p.xihe.cp.policy;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record SessionTemporaryGrant(
        UUID id,
        UUID sessionId,
        UUID workspaceId,
        UUID principalId,
        List<GrantIntersectionEvaluator.PermissionAtom> atoms,
        UUID grantedByUserId,
        Instant grantedAt,
        Instant expiresAt,
        UUID revokedByUserId,
        Instant revokedAt) {
    public SessionTemporaryGrant {
        atoms = atoms == null ? List.of() : List.copyOf(atoms);
    }
    public boolean liveAt(Instant now) {
        return revokedAt == null && now != null && expiresAt != null && expiresAt.isAfter(now);
    }
    public String atomLabels() {
        StringBuilder builder = new StringBuilder();
        for (GrantIntersectionEvaluator.PermissionAtom atom : atoms) {
            if (builder.length() > 0) {
                builder.append(',');
            }
            builder.append(atom.actionClass()).append('@').append(atom.resource());
        }
        return builder.toString();
    }
}
