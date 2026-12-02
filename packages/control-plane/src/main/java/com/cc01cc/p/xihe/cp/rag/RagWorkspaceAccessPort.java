package com.cc01cc.p.xihe.cp.rag;

/** Checks workspace reachability for a RAG caller without importing the workspace implementation. */
public interface RagWorkspaceAccessPort {

    void requireAccessible(String workspaceId, String userId);
}
