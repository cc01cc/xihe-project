package com.cc01cc.p.xihe.cp.calendaraccess;

import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import org.springframework.stereotype.Component;
import java.util.Optional;
import java.util.UUID;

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
