package com.cc01cc.p.xihe.cp.mcp.proxy;

import com.cc01cc.p.xihe.cp.chat.ChatRunStatusReadService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Optional;
import java.util.UUID;

/**
 * task-1591: resolves the responder identity of one run-bound tool call.
 *
 * <p>Empty means <b>deny</b>. The caller must fail closed rather than fall back to the Session
 * the default TO: that fallback is exactly the "two principals for one Run" defect this card removes.</p>
 */
public final class McpProxyResponderResolver {

    private static final Logger logger = LoggerFactory.getLogger(McpProxyResponderResolver.class);

    private final ChatRunStatusReadService runStatusRead;

    public McpProxyResponderResolver(ChatRunStatusReadService runStatusRead) {
        this.runStatusRead = runStatusRead;
    }

    /** The run's own principal stamp; empty when the run is unknown, unreadable or principal-less. */
    public Optional<String> resolve(String runId) {
        if (runId == null || runId.isBlank() || runStatusRead == null) {
            return Optional.empty();
        }
        try {
            return runStatusRead.agentPrincipalIdByRunId(runId).map(UUID::toString);
        } catch (RuntimeException unreadable) {
            logger.warn("[POLICY] event=run_responder_unresolved reason={} runId={}",
                    unreadable.getClass().getSimpleName(), runId);
            return Optional.empty();
        }
    }
}
