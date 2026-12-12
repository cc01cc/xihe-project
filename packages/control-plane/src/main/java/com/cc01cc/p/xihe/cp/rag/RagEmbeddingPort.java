package com.cc01cc.p.xihe.cp.rag;

import java.util.List;

@FunctionalInterface
public interface RagEmbeddingPort {
    int MAX_BATCH_TEXTS = 64;
    int MAX_BATCH_CHARS = 60_000;
    List<float[]> embed(RagEmbeddingProfile profile, String credentialLease, List<String> texts);
    default List<float[]> embedForRun(RagEmbeddingProfile profile, String credentialLease,
                                      List<String> texts, String runId) {
        throw new UnsupportedOperationException("Run-bound embedding is not supported");
    }
}
