package com.cc01cc.p.xihe.cp.calendaraccess;

import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.UUID;

/**
 * The only Agent fact the calendar disclosure adapter needs: the persisted content policy.
 *
 * <p>It lives in the composition package, not in {@code cp.agent}, so the adapter can stay free of
 * a calendar-package dependency on the Agent slice's internal classes.</p>
 */
@Component
public class AgentPrincipalReader {

    private final AgentPrincipalRepository principals;

    public AgentPrincipalReader(AgentPrincipalRepository principals) {
        this.principals = principals;
    }

    public Optional<Policy> find(UUID principalId) {
        return principals.findById(principalId)
                .filter(row -> row.getDisabledAt() == null)
                .map(AgentPrincipalReader::toPolicy);
    }

    private static Policy toPolicy(AgentPrincipal principal) {
        return new Policy(principal.getContentVisibilityPolicy(),
                principal.getDataPartition());
    }

    public record Policy(String contentVisibilityPolicy, String dataPartition) {
    }
}
