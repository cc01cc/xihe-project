package com.cc01cc.p.xihe.cp.harness;

import java.util.UUID;

/** Writes one normalized versioned projection domain atomically. */
public interface HarnessDomainStore {

    void apply(UUID workspaceId, UUID sourceRowId, HarnessDomainPayload payload);
}
