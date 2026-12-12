package com.cc01cc.p.xihe.cp.rag;

public interface RagWorkspaceAccessPort {
    void requireAccessible(String workspaceId, String userId);
}
