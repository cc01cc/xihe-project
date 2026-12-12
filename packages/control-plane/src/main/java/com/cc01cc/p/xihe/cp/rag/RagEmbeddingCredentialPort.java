package com.cc01cc.p.xihe.cp.rag;

public interface RagEmbeddingCredentialPort {
    String issueRagLease(RagEmbeddingProfile profile, String userId, String workspaceId,
                         String sessionId, String runId);
}
