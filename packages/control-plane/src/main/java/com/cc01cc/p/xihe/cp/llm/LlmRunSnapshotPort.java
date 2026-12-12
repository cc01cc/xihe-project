package com.cc01cc.p.xihe.cp.llm;

import java.util.Optional;
import java.util.UUID;

public interface LlmRunSnapshotPort {
    Optional<LlmRunSnapshot> findById(UUID runId);
}
