package com.cc01cc.p.xihe.cp.auth;

import com.cc01cc.p.xihe.cp.policy.CapabilityAuthorities;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import java.util.List;

public final class AgentServiceAuthentication extends UsernamePasswordAuthenticationToken {
    private static final long serialVersionUID = 1L;
    private AgentServiceAuthentication() {
        super("agent-service", null,
                List.of(new SimpleGrantedAuthority(CapabilityAuthorities.CAP_AGENT_SERVICE)));
    }
    public static AgentServiceAuthentication of() {
        return new AgentServiceAuthentication();
    }
}
