package com.cc01cc.p.xihe.cp.policy;

public interface PolicyContextProvider {
    PolicyContext load(String userId, String workspaceId, String sessionId);
    default PolicyContext load(String userId, String workspaceId, String sessionId, String principalId) {
        return load(userId, workspaceId, sessionId);
    }
}
