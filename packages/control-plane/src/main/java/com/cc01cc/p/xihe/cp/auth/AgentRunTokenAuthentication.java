package com.cc01cc.p.xihe.cp.auth;

import com.cc01cc.p.xihe.cp.policy.CapabilityAuthorities;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import java.util.List;
import java.util.Optional;

public final class AgentRunTokenAuthentication extends UsernamePasswordAuthenticationToken {
    private static final long serialVersionUID = 1L;
    public static final String ROLE_AGENT_RUN = "ROLE_AGENT_RUN";
    private final transient RunTokenContext runContext;
    private AgentRunTokenAuthentication(String name, RunTokenContext runContext) {
        super(name, null, List.of(
                new SimpleGrantedAuthority(CapabilityAuthorities.CAP_INTERNAL_SERVICE),
                new SimpleGrantedAuthority(ROLE_AGENT_RUN)));
        this.runContext = runContext;
    }
    public static AgentRunTokenAuthentication of(RunTokenContext context) {
        return new AgentRunTokenAuthentication("agent-run:" + context.runId(), context);
    }
    public RunTokenContext runContext() {
        return runContext;
    }
    public static Optional<RunTokenContext> contextOf(Authentication authentication) {
        if (authentication instanceof AgentRunTokenAuthentication runAuth) {
            return Optional.ofNullable(runAuth.runContext());
        }
        return Optional.empty();
    }
}
