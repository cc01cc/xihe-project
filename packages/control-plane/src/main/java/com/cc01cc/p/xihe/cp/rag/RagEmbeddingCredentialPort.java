package com.cc01cc.p.xihe.cp.rag;

/**
 * Issues provider credential leases for embedding dispatch.
 *
 * <p>Only the token string crosses this boundary. The profile fields above already carry the
 * connection/provider/model/revision binding that the provider layer re-validates at issue time,
 * so RAG never imports the provider credential implementation.</p>
 */
public interface RagEmbeddingCredentialPort {

    String issueRagLease(RagEmbeddingProfile profile, String userId, String workspaceId,
                         String sessionId, String runId);
}
