package com.cc01cc.p.xihe.cp.chat.service;

import com.cc01cc.p.xihe.cp.audit.ToolBridgeRunLookup;
import com.cc01cc.p.xihe.cp.auth.AgentRunTokenAuthentication;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;

import java.util.Optional;
import java.util.UUID;

/** Read-only attribution lookup adapter for {@link ToolBridgeRunLookup}. */
@Service
public class ChatRunAttributionService implements ToolBridgeRunLookup {

    private final ChatRunRepository chatRuns;

    public ChatRunAttributionService(ChatRunRepository chatRuns) {
        this.chatRuns = chatRuns;
    }

    @Override
    public Optional<RunAttribution> findRunAttribution(UUID runId) {
        return chatRuns.findById(runId)
                .map(run -> new RunAttribution(run.getSessionId(), run.getUserId(), run.getWorkspaceId()));
    }

    @Override
    public Optional<RunContext> extractRunContext(Authentication authentication) {
        return AgentRunTokenAuthentication.contextOf(authentication)
                .map(ctx -> new RunContext(ctx.runId(), ctx.sessionId()));
    }
}
