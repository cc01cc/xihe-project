package com.cc01cc.p.xihe.cp.rag;

public interface RagRequestContextPort {
    String userId();
    String workspaceId();
    void requireWorkspaceMatches(String workspaceId);
}
