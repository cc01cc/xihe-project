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

    /**
     * task-1866: the HTTP read face's per-layer budget row. The stored cap is what the caller
     * configured on this layer; the effective cap is that value after every ancestor has been
     * applied. Usage is the counter projection of the same window. {@code sourceLayer} names the
     * layer whose configured value actually produced the effective cap, so "inherited from
     * instance" and "written on workspace" are distinguishable.
     */
    public record SnapshotLayer(
            String kind,
            String scopeId,
            String serverName,
            Metric calls,
            Metric bytes,
            Integer softPct,
            boolean softThresholdTriggered,
            String period,
            Instant windowStart,
            int depthLimit,
            int runFanoutLimit) {
    }

    /** One metric on one layer: configured, effective, used, remaining and its provenance. */
    public record Metric(long used, Long configured, Long effective, Long remaining,
                         String sourceLayer) {
    }

    /** task-1866: the whole layer chain plus instance-wide depth/fan-out limits. */
    public record Snapshot(
            String serverName,
            String period,
            Instant windowStart,
            int depthLimit,
            int runFanoutLimit,
            List<SnapshotLayer> layers) {
    }

    public record InstanceLimit(
            String serverName,
            String period,
            Long maxCalls,
            Long maxBytes,
            int softPct,
            int depthLimit,
            int runFanoutLimit) {
    }

    /** A configured instance row plus its effective ancestors for one server. */
    public record InstanceSettings(
            String serverName,
            String period,
            Long maxCalls,
            Long maxBytes,
            int softPct,
            int depthLimit,
            int runFanoutLimit,
            boolean configured) {
    }

    /**
     * task-1866: one layer with both the value written on that layer and the value after the
     * ancestor chain has tightened it. {@code sourceLayer} names the layer that produced the
     * effective value; a child row that widens its parent is still clamped at read time, so a
     * pre-existing bad row cannot hide behind a "configured" number.
     */
    public record DetailedLayer(
            String kind,
            UUID counterScopeId,
            String scopeId,
            Long configuredCalls,
            Long configuredBytes,
            Integer configuredSoftPct,
            Long effectiveCalls,
            Long effectiveBytes,
            int effectiveSoftPct,
            String sourceCalls,
            String sourceBytes) {
    }

    /** task-1866: full effective chain for one server; usage is read from the same counters. */
    public record DetailedCaps(
            String serverName,
            String period,
            Instant windowStart,
            List<DetailedLayer> layers,
            int depthLimit,
            int runFanoutLimit) {

        public DetailedCaps {
            layers = List.copyOf(layers);
        }
    }
}
