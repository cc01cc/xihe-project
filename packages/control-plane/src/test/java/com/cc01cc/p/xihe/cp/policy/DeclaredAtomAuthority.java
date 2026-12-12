package com.cc01cc.p.xihe.cp.policy;

import java.util.Set;
import java.util.UUID;

public final class DeclaredAtomAuthority extends RequesterAuthority {
    private final Set<String> declared;
    public DeclaredAtomAuthority(String... atoms) {
        super(null, null, null, OrgUnitGrantsTestFixture.withoutRows());
        this.declared = Set.of(atoms);
    }
    @Override
    public boolean holdsActionAtom(UUID subjectId, String actionClass, UUID workspaceId) {
        return subjectId != null && actionClass != null && declared.contains(actionClass);
    }
    @Override
    public boolean allowsForUser(PolicyRequest request, UUID scopeWorkspaceId) {
        if (request == null || request.userId() == null || request.actionClasses().isEmpty()) {
            return false;
        }
        return request.actionClasses().stream().allMatch(declared::contains);
    }
}
