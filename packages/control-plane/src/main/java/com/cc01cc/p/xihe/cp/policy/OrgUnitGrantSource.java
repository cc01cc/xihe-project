package com.cc01cc.p.xihe.cp.policy;

public interface OrgUnitGrantSource {
    OrgUnitGrantExpander.Rows rowsFor(OrgUnitGrantExpander.MemberRef member);
}
