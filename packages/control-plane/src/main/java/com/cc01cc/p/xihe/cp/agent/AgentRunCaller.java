package com.cc01cc.p.xihe.cp.agent;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * The one predicate the Agent slice uses to answer "is the current request carried by an Agent
 * run rather than a human or the instance service token?".
 *
 * <p>It reads the granted authority name, not the auth class, so {@code cp.agent} no longer
 * imports {@code cp.auth} just to distinguish a run credential from a user JWT.</p>
 */
public final class AgentRunCaller {

    /** The authority granted to a verified Agent run token; kept in sync with the auth filter. */
    public static final String AUTHORITY = "ROLE_AGENT_RUN";

    private AgentRunCaller() {
    }

    public static boolean currentRequestIsAgentRun() {
        return isAgentRun(SecurityContextHolder.getContext().getAuthentication());
    }

    public static boolean isAgentRun(Authentication authentication) {
        if (authentication == null) {
            return false;
        }
        for (GrantedAuthority authority : authentication.getAuthorities()) {
            if (AUTHORITY.equals(authority.getAuthority())) {
                return true;
            }
        }
        return false;
    }
}
