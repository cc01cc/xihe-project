package com.cc01cc.p.xihe.cp.agent;

import com.cc01cc.p.xihe.cp.chat.PrincipalSessionReadService;
import com.cc01cc.p.xihe.cp.service.AgentSpawnSessionReadService;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Wire projections for the Agent governance summary. */
public final class AgentGovernanceWireView {

    private AgentGovernanceWireView() {
    }

    public record Binding(UUID workspaceId, boolean bound, String capSource) {
    }

    public record Governance(UUID principalId, String name, UUID ownerUserId, boolean disabled,
                             Instant disabledAt, String origin, String defaultModelProvider,
                             String defaultModelName, boolean acceptsDelegation, Binding binding,
                             PrincipalSessionReadService.Counts participationCounts,
                             List<PrincipalSessionReadService.Row> sessions,
                             AgentSpawnSessionReadService.Counts delegatedSessionCounts,
                             List<RunSummary> runs) {
        public Governance {
            sessions = List.copyOf(sessions);
            runs = List.copyOf(runs);
        }
    }

    public record RunSummary(UUID runId, UUID sessionId, String status, Instant startedAt,
                             Instant finishedAt, String trigger, String origin,
                             String parentRunId, String errorCode) {
    }

}
