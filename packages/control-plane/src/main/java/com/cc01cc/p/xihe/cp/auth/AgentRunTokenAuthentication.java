package com.cc01cc.p.xihe.cp.auth;

import com.cc01cc.p.xihe.cp.policy.CapabilityAuthorities;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.util.List;
import java.util.Optional;

/**
 * Authentication produced by a per-run credential (task-1231).
 *
 * <p>It still carries {@code ROLE_INTERNAL_SERVICE} as a compatibility authority until W3 deletes
 * it, but that is no longer what admits the transport: {@code /internal/v1/**} and the ten internal
 * endpoints judge {@code hasAuthority('cap:internal_service')} (task-1255 W1), which this principal
 * also carries. What matters for narrowing is that the principal is no longer
 * anonymous: {@link #runContext()} narrows it to exactly one run, and
 * {@code McpProxyController.authorize()} asks {@link RunTokenContext#covers} whether the request's
 * declared workspace / session are inside that run — a contradiction answers
 * 403 {@code RUN_CONTEXT_MISMATCH} instead of being overridden.</p>
 */
public final class AgentRunTokenAuthentication extends UsernamePasswordAuthenticationToken {

    private static final long serialVersionUID = 1L;

    /** Marker authority; nothing in the security config matches it yet, it is for callers. */
    public static final String ROLE_AGENT_RUN = "ROLE_AGENT_RUN";

    private final transient RunTokenContext runContext;

    private AgentRunTokenAuthentication(String name, RunTokenContext runContext) {
        super(name, null, List.of(
                // Legacy role is kept for W3 compatibility only; the transport judges the capability.
                new SimpleGrantedAuthority(CapabilityAuthorities.LEGACY_ROLE_INTERNAL_SERVICE),
                new SimpleGrantedAuthority(CapabilityAuthorities.CAP_INTERNAL_SERVICE),
                // Distinguishes a run credential from the instance-wide service token.
                new SimpleGrantedAuthority(ROLE_AGENT_RUN)));
        this.runContext = runContext;
    }

    public static AgentRunTokenAuthentication of(RunTokenContext context) {
        return new AgentRunTokenAuthentication("agent-run:" + context.runId(), context);
    }

    public RunTokenContext runContext() {
        return runContext;
    }

    /**
     * The run context of the current request, or empty when the caller authenticated with the
     * instance-wide service token (or with a user JWT).
     */
    public static Optional<RunTokenContext> contextOf(Authentication authentication) {
        if (authentication instanceof AgentRunTokenAuthentication runAuth) {
            return Optional.ofNullable(runAuth.runContext());
        }
        return Optional.empty();
    }
}
