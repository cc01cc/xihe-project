package com.cc01cc.p.xihe.cp.auth;

import com.cc01cc.p.xihe.cp.policy.CapabilityAuthorities;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.util.List;

/**
 * Synthetic identity for the Agent's connection-scoped service calls.
 *
 * <p>This is deliberately separate from the Runtime transport identity and
 * from a run-bound Lease: the Agent uses it only on the explicitly enumerated
 * connection-scoped endpoints that exist before any run does.</p>
 */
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
