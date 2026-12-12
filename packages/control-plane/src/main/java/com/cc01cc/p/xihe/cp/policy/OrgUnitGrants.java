package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

@Component
public class OrgUnitGrants {
    private static final Logger logger = LoggerFactory.getLogger(OrgUnitGrants.class);
    private final OrgUnitGrantExpander expander;
    private final OrgUnitGrantSource source;
    public OrgUnitGrants(OrgUnitGrantExpander expander, OrgUnitGrantSource source) {
        this.expander = expander;
        this.source = source;
    }
    public Collection<AuthorizationGrant> forPrincipal(String principalType, UUID subjectId) {
        if (subjectId == null) {
            return List.of();
        }
        String memberKind = memberKindOf(principalType);
        if (memberKind == null) {
            logger.warn("[POLICY] event=org_unit_grants_unknown_principal principalType={} subject={}",
                    principalType, subjectId);
            return List.of();
        }
        OrgUnitGrantExpander.MemberRef member = new OrgUnitGrantExpander.MemberRef(memberKind, subjectId);
        return expander.expand(member, source.rowsFor(member));
    }
    public static List<AuthorizationGrant> merge(List<AuthorizationGrant> scoped,
                                                Collection<AuthorizationGrant> expanded) {
        if (expanded.isEmpty()) {
            return scoped;
        }
        List<AuthorizationGrant> merged = new ArrayList<>(scoped.size() + expanded.size());
        merged.addAll(scoped);
        merged.addAll(expanded);
        return merged;
    }
    static String memberKindOf(String principalType) {
        if (GrantPrincipalPathResolver.USER.equals(principalType)) {
            return OrgUnitGrantExpander.MEMBER_HUMAN;
        }
        if (GrantPrincipalPathResolver.AGENT_PRINCIPAL.equals(principalType)) {
            return OrgUnitGrantExpander.MEMBER_AGENT_PRINCIPAL;
        }
        return null;
    }
}
