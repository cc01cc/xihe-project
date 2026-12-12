package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.policy.PolicyContext;
import com.cc01cc.p.xihe.cp.policy.PolicyEffect;
import com.cc01cc.p.xihe.cp.policy.PolicyEngine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import java.util.ArrayList;
import java.util.List;

@Service
public class SessionCommandCatalog {
    private static final Logger logger = LoggerFactory.getLogger(SessionCommandCatalog.class);
    static final String SOURCE_BUILTIN = "builtin";
    static final String COMMAND_EXPORT = "/export";
    static final String COMMAND_COMPACT = "/compact";
    static final String CARRIER_EXPORT = "read_file";
    private static final String REASON_APPROVAL_REQUIRED = "approval_required";
    private static final String REASON_DENIED = "denied";
    private static final String REASON_POLICY_UNAVAILABLE = "policy_unavailable";
    static final String REASON_BRANCH_LOCKED = "branch_locked";
    private static final String VERDICT_ALLOW = "allow";
    private static final String EXPORT_POLICY_BODY = "{\"params\":{\"arguments\":{\"path\":\".\"}}}";
    private final PolicyEngine policyEngine;
    private final ChatActiveRunRegistry activeRunRegistry;
    public SessionCommandCatalog(PolicyEngine policyEngine, ChatActiveRunRegistry activeRunRegistry) {
        this.policyEngine = policyEngine;
        this.activeRunRegistry = activeRunRegistry;
    }
    public record CommandView(String name, String source, boolean available, String reason) { }
    public record CommandList(List<CommandView> commands) { }
    public CommandList list(String sessionId, String userId, String workspaceId) {
        List<CommandView> commands = new ArrayList<>();
        commands.add(exportCommand(sessionId, userId, workspaceId));
        commands.add(compactCommand(sessionId));
        return new CommandList(List.copyOf(commands));
    }
    private CommandView exportCommand(String sessionId, String userId, String workspaceId) {
        String verdict;
        String reason;
        try {
            PolicyContext context = policyEngine.loadContext(userId, workspaceId, sessionId);
            PolicyEffect effect = policyEngine
                    .evaluateVerdict(context, CARRIER_EXPORT, EXPORT_POLICY_BODY, sessionId, null, userId, workspaceId)
                    .effect();
            if (effect == PolicyEffect.ALLOW) {
                verdict = VERDICT_ALLOW;
                reason = null;
            } else if (effect == PolicyEffect.ASK) {
                verdict = REASON_APPROVAL_REQUIRED;
                reason = REASON_APPROVAL_REQUIRED;
            } else {
                verdict = REASON_DENIED;
                reason = REASON_DENIED;
            }
        } catch (RuntimeException policyFailure) {
            logger.warn("[LIFECYCLE] service=cp event=command_availability_policy_failed sessionId={} command={} errorType={}",
                    sessionId, COMMAND_EXPORT, policyFailure.getClass().getSimpleName());
            verdict = REASON_POLICY_UNAVAILABLE;
            reason = REASON_POLICY_UNAVAILABLE;
        }
        logAvailability(sessionId, COMMAND_EXPORT, CARRIER_EXPORT, verdict);
        return new CommandView(COMMAND_EXPORT, SOURCE_BUILTIN, VERDICT_ALLOW.equals(verdict), reason);
    }
    private CommandView compactCommand(String sessionId) {
        boolean runActive = activeRunRegistry.hasActive(sessionId);
        String verdict = runActive ? REASON_BRANCH_LOCKED : VERDICT_ALLOW;
        logAvailability(sessionId, COMMAND_COMPACT, "session.compact", verdict);
        return new CommandView(COMMAND_COMPACT, SOURCE_BUILTIN, !runActive,
                runActive ? REASON_BRANCH_LOCKED : null);
    }
    private void logAvailability(String sessionId, String command, String carrier, String verdict) {
        logger.info("[LIFECYCLE] service=cp event=command_availability sessionId={} command={} policyTool={} verdict={}",
                sessionId, command, carrier, verdict);
    }
}
