package com.cc01cc.p.xihe.cp.mcp;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * task-1524 (DEV-018 §2-§3): wire-neutral value types shared by the MCP budget resolver, store
 * and ledger service. A null cap means "inherit the parent" and, at the instance layer, "no limit".
 */
public final class McpBudgetTypes {

    public static final String LEVEL_INSTANCE = "instance";
    public static final String LEVEL_WORKSPACE = "workspace";
    public static final String LEVEL_SESSION = "session";
    public static final String LEVEL_RUN = "run";

    public static final String PHASE_RESERVED = "reserved";
    public static final String PHASE_SETTLED = "settled";
    public static final String PHASE_RELEASED = "released";

    private McpBudgetTypes() {
    }

    /** One call's estimated or actual cost. */
    public record Estimate(long calls, long tokens, long bytes) {

        public Estimate {
            if (calls < 0 || tokens < 0 || bytes < 0) {
                throw new IllegalArgumentException("budget cost must be non-negative");
            }
        }

        public boolean exceeds(Estimate other) {
            return calls > other.calls || tokens > other.tokens || bytes > other.bytes;
        }
    }

    /**
     * One node of the instance -> workspace -> session* -> run chain. {@code counterScopeId} is
     * the UUID stored in {@code mcp_budget_counters.scope_id}; {@code scopeId} is the value the
     * 429 body exposes (the server name for the instance node, a UUID otherwise).
     */
    public record Layer(
            String kind,
            UUID counterScopeId,
            String scopeId,
            Long capCalls,
            Long capTokens,
            Long capBytes,
            Integer softPct) {
    }

    /** Resolved effective caps for one call, in the fixed reserve order. */
    public record Caps(
            String serverName,
            String period,
            Instant windowStart,
            List<Layer> layers,
            int depthLimit,
            int runFanoutLimit) {

        public Caps {
            layers = List.copyOf(layers);
        }
    }

    /** The {@code reserved} entry reloaded to settle or release a call. */
    public record Reservation(
            UUID entryId,
            UUID operationItemId,
            UUID workspaceId,
            String serverName,
            UUID principalId,
            UUID runId,
            UUID sessionId,
            String sessionPath,
            Estimate estimate,
            Instant createdAt) {
    }

    /** Current counter reading plus the effective cap for one layer. */
    public record Reading(
            String kind,
            String scopeId,
            Long capCalls,
            Long capTokens,
            Long capBytes,
            long usedCalls,
            long usedTokens,
            long usedBytes) {
    }
}
