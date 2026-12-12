package com.cc01cc.p.xihe.cp.policy;

public class BuiltinPolicyContextProvider implements PolicyContextProvider {
    @Override
    public PolicyContext load(String userId, String workspaceId, String sessionId) {
        return PolicyContext.EMPTY;
    }
}
