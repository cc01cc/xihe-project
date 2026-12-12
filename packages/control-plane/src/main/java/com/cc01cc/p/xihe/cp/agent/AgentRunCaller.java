package com.cc01cc.p.xihe.cp.agent;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

public final class AgentRunCaller {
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
