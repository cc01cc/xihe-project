package com.cc01cc.p.xihe.cp.auth;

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
    public static final long ALL_RUN = AGENT_CHECKPOINT | TOOL_AUDIT | CONTEXT | CHAT_RUN
            | ATTACHMENT | HARNESS | LLM | POLICY_QUERY | PROVIDER_LEASE | AGENT_SPAWN | MCP;
    private RunLeaseOperations() {
    }
    public static boolean allows(long mask, long required) {
        return required == 0 || (mask & required) == required;
    }
}
