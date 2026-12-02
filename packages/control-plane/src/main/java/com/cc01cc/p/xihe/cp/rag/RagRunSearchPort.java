package com.cc01cc.p.xihe.cp.rag;

import java.util.Map;
import java.util.UUID;

public interface RagRunSearchPort {
    Map<String, Object> searchForRun(UUID runId, UUID userId, UUID workspaceId,
                                     String query, int topK, double minScore);
}
