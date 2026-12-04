package com.cc01cc.p.xihe.cp.harness;

import java.util.UUID;

/** Writes one normalized versioned projection domain atomically. */
public interface HarnessDomainStore {

    void apply(UUID workspaceId, UUID sourceRowId, HarnessDomainPayload payload);

    ProjectionStats stats(UUID workspaceId, String sourceSessionId);

    void deleteDshV4(UUID workspaceId, String sourceSessionId);

    record ProjectionStats(
            int sessions,
            int edges,
            int events,
            int tasks,
            int todos,
            int subagents) {
    }
}
