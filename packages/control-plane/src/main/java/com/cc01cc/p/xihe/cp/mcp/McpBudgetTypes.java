package com.cc01cc.p.xihe.cp.mcp;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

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
    public record Layer(
            String kind,
            UUID counterScopeId,
            String scopeId,
            Long capCalls,
            Long capTokens,
            Long capBytes,
            Integer softPct) {
    }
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
    public record Metric(long used, Long configured, Long effective, Long remaining,
                         String sourceLayer) {
    }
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
