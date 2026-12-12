package com.cc01cc.p.xihe.cp.policy;

/**
 * Built-in-only context: no persisted layers or faces. Used where identity is unavailable
 * and as the default in unit tests.
 */
public class BuiltinPolicyContextProvider implements PolicyContextProvider {

    @Override
    public PolicyContext load(String userId, String workspaceId, String sessionId) {
        return PolicyContext.EMPTY;
    }
}
