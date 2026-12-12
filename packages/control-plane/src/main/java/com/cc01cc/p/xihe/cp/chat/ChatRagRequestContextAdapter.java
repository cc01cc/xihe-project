package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.rag.RagRequestContextPort;
import org.springframework.stereotype.Component;

@Component
public class ChatRagRequestContextAdapter implements RagRequestContextPort {
    @Override
    public String userId() {
        return TenantContext.getUserId();
    }
    @Override
    public String workspaceId() {
        return TenantContext.getWorkspaceId();
    }
    @Override
    public void requireWorkspaceMatches(String workspaceId) {
        TenantContext.requireWorkspaceMatches(workspaceId);
    }
}
