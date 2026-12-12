package com.cc01cc.p.xihe.cp.calendar;

import com.cc01cc.p.xihe.cp.policy.repository.OrgUnitReadRepository;
import org.springframework.stereotype.Service;
import java.util.UUID;

@Service
public class CalendarOrgAudience {
    private final OrgUnitReadRepository orgUnits;
    private final CalendarAgentLookup agents;
    public CalendarOrgAudience(OrgUnitReadRepository orgUnits, CalendarAgentLookup agents) {
        this.orgUnits = orgUnits;
        this.agents = agents;
    }
    public boolean isNamedAudience(UUID actorId, CalendarSubject calendar,
                                   CalendarVisibility.Settings settings) {
        String path = orgUnits.findHumanMembership(actorId).map(row -> row.path()).orElse(null);
        if (path == null) {
            return false;
        }
        String ownerPath = ownerPath(calendar);
        if (ownerPath == null) {
            return false;
        }
        if (settings.audiences().contains(CalendarVisibility.AUD_ORG_SUBTREE)) {
            if (isDescendant(path, ownerPath)) {
                return true;
            }
        }
        if (settings.audiences().contains(CalendarVisibility.AUD_ORG_ANCESTORS)) {
            return isDescendant(ownerPath, path);
        }
        return false;
    }
    private String ownerPath(CalendarSubject calendar) {
        UUID owner = calendar.getOwnerPrincipalId();
        if (CalendarSubject.OWNER_HUMAN.equals(calendar.getOwnerPrincipalKind())) {
            return orgUnits.findHumanMembership(owner).map(row -> row.path()).orElse(null);
        }
        return agents.find(owner).map(CalendarAgentLookup.AgentRef::ownerUserId)
                .map(orgUnits::findHumanMembership)
                .flatMap(row -> row)
                .map(row -> row.path())
                .orElse(null);
    }
    private static boolean isDescendant(String candidate, String ancestor) {
        return ancestor != null && candidate.equals(ancestor)
                || (ancestor != null && candidate.startsWith(ancestor + "."));
    }
}
