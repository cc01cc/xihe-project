package com.cc01cc.p.xihe.cp.policy;

import java.util.List;

public final class OrgUnitGrantsTestFixture {
    private OrgUnitGrantsTestFixture() {
    }
    public static OrgUnitGrants withoutRows() {
        return new OrgUnitGrants(new OrgUnitGrantExpander(),
                member -> new OrgUnitGrantExpander.Rows(List.of(), List.of(), List.of()));
    }
}
