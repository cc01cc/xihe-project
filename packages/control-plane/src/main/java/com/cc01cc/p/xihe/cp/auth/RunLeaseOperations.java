package com.cc01cc.p.xihe.cp.auth;

/**
 * Operation bits carried by a run-bound Lease.
 *
 * <p>The mask is signed into the credential, so a holder cannot widen its
 * authority by editing a header. Each run-scoped CP surface maps to exactly
 * one bit through {@code RunLeaseEndpointPolicy}; the Runtime checks the MCP
 * bit before it accepts a CP-proxied tool call.</p>
 */
public final class RunLeaseOperations {

    public static final long AGENT_CHECKPOINT = 1L << 0;
    public static final long TOOL_AUDIT = 1L << 1;
    public static final long CONTEXT = 1L << 2;
    public static final long CHAT_RUN = 1L << 3;
    public static final long ATTACHMENT = 1L << 4;
    public static final long HARNESS = 1L << 5;
    public static final long LLM = 1L << 6;
    public static final long POLICY_QUERY = 1L << 7;
    public static final long PROVIDER_LEASE = 1L << 8;
    public static final long AGENT_SPAWN = 1L << 9;
    public static final long MCP = 1L << 10;

    /** Every operation a normal run credential may use. */
    public static final long ALL_RUN = AGENT_CHECKPOINT | TOOL_AUDIT | CONTEXT | CHAT_RUN
            | ATTACHMENT | HARNESS | LLM | POLICY_QUERY | PROVIDER_LEASE | AGENT_SPAWN | MCP;

    private RunLeaseOperations() {
    }

    public static boolean allows(long mask, long required) {
        return required == 0 || (mask & required) == required;
    }
}
