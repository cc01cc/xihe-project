package com.cc01cc.p.xihe.cp.rag;

/** Request identity as seen by the RAG surface. */
public interface RagRequestContextPort {

    String userId();

    String workspaceId();

    void requireWorkspaceMatches(String workspaceId);
}
