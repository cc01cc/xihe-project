package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.provider.ProviderCredentialLeaseService;
import com.cc01cc.p.xihe.cp.rag.RagEmbeddingCredentialPort;
import com.cc01cc.p.xihe.cp.rag.RagEmbeddingProfile;
import org.springframework.stereotype.Component;

/** Chat-owned lease issuer for the RAG embedding data plane. */
@Component
public class ChatRagEmbeddingCredentialAdapter implements RagEmbeddingCredentialPort {

    private final ProviderCredentialLeaseService leases;

    public ChatRagEmbeddingCredentialAdapter(ProviderCredentialLeaseService leases) {
        this.leases = leases;
    }

    @Override
    public String issueRagLease(RagEmbeddingProfile profile, String userId, String workspaceId,
                                String sessionId, String runId) {
        return leases.issue(userId, workspaceId, sessionId, runId,
                profile.providerConnectionId(), profile.providerId(), profile.modelId(),
                profile.connectionRevision()).token();
    }
}
